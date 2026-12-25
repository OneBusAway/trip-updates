# 14 — Operations and tooling

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies everything an operator touches that is not the
prediction pipeline itself:

- **Monitoring** — the periodic health checks that run inside a Core process,
  their thresholds, their notification rules, the records they write, and what
  the server-status service returns.
- **Maintenance** — the job that archives old log files to cold storage.
- **Command-line programs** — schema generation, database connectivity test,
  API key and web agency creation, and three data-conversion utilities; plus
  one consolidated table of every executable entry point in the system.
- **Agency-specific code** — a triage table of everything under `custom/` and
  `worldbank/`, so the decision to drop it is an informed one.
- **Build, packaging and deployment** — the module graph, the artifacts, the
  container images, the environment variables and ports, the continuous
  integration job, and the operational lifecycle stated as runbooks.

Derived from (paths relative to `transitclock/src/main/java/org/transitclock/`
unless they start with a module or repository-root name):

| Area | Source |
|---|---|
| Monitoring | `monitoring/**`, `utils/EmailSender.java`, `ipc/servers/ServerStatusServer.java`, `ipc/data/IpcServerStatus.java`, `transitclockApi/.../api/data/ApiServerStatus.java`, tests in `transitclock/src/test/java/org/transitclock/monitoring/**` |
| Maintenance | `maintenance/**`, `transitclock/src/main/resources/scripts/*.sh` |
| Command-line programs | `applications/SchemaGenerator.java`, `DbTest.java`, `CreateAPIKey.java`, `CreateWebAgency.java`, `AvlReportsFromDbToCsv.java`, `ConvertGtfsRtToCsvFile.java`, `OffsetGtfsLocsForChina.java`; test `transitclock/src/test/java/org/transitclock/applications/SchemaGeneratorTest.java` |
| Agency-specific code | `custom/**`, `worldbank/**` |
| Build and deployment | `pom.xml` and every module `pom.xml`, `docker/Dockerfile`, `docker/postgres-init.sh`, `docker-compose.yml`, `docker-compose.dev.yml`, `quickstart.sh`, `.env.example`, `docs/setup.md`, `docs/quickstart.md`, `docs/examples/*`, `BUILD.md`, `README.md`, `transitclock/README.md`, `.github/workflows/ci.yml`, `transitclock/src/main/resources/tomcat/config/*`, `tools/**` |

Left to other sections:

- The configuration framework, how a module is started from
  `transitclock.modules.optionalModulesList`, logging, and Core start-up:
  `02-configuration-and-runtime.md`.
- `GtfsFileProcessor` and the `GtfsUpdatedModule`: `04-gtfs-import.md`.
- The AVL-source modules among the agency-specific classes, in detail:
  `05-avl-ingestion.md`.
- `UpdateTravelTimes` and `ScheduleGenerator`:
  `09-travel-times-and-prediction-accuracy.md`.
- `RmiQuery` and the remote interfaces (including the transport of the
  server-status interface): `10-service-interfaces.md`.
- API key validation, the web agency registry, and the REST command
  `command/serverStatus`: `11-rest-api.md`.
- The GTFS-realtime example producer under `worldbank/`:
  `12-realtime-feeds-and-commands.md`.
- The web UI, including its status and dashboard pages:
  `13-web-ui-and-reports.md`.
- `tools/wmata_capture` and the test fixtures: `15-end-to-end-acceptance.md`.
- The `MonitoringEvents` and `DbTest` tables as schema:
  `01-domain-model-and-schema.md`.

## 2. Concepts

- **Core** — the long-running engine process. One Core process serves exactly
  one agency.
- **Agency** — the tenant. Identified by `transitclock.core.agencyId`. An
  agency has its own database and its own Core process.
- **Web database** — a separate database, by convention named `web`, that
  holds the *web agency* registry and the API keys. It is shared by all
  agencies served by one API deployment. Every program finds it through the
  parameter `transitclock.db.dbName`; only `CreateWebAgency` falls back to
  the name `web` when that parameter is unset (OPS-073, OPS-074).
- **Web agency** — a row in the web database that tells the API tier, for one
  agency id, which host its Core runs on and how to reach its database.
- **Monitor** — one health check. It has a *type* (a short display name), and
  each time it is evaluated it produces a *triggered* flag (true means a
  problem), a human-readable *message*, an optional numeric *value*, and a
  list of labelled *stats* for display.
- **Agency monitor** — the ordered set of monitors for one agency, held for
  the life of the process so that each monitor remembers whether it was
  triggered last time.
- **Monitoring cycle** — one evaluation of every monitor in the agency
  monitor, in order.
- **Acceptable even if triggered** — a secondary check that a monitor may
  implement. When the primary check reports a problem but the secondary check
  says the problem is expected (no AVL data, but no vehicle is scheduled to be
  running), no notification is sent.
- **Hysteresis gap** — an amount by which a monitor's threshold is moved once
  the monitor is triggered, so that a value hovering at the threshold does not
  produce a stream of alternating notifications.
- **Active block** — a block (a vehicle's scheduled work for a day) whose
  scheduled time span contains the current time. Defined in
  `06-matching.md`; monitoring uses `BlocksInfo.getCurrentlyActiveBlocks()`
  with the default before/after allowances
  `transitclock.core.blockactiveForTimeBeforeSecs` (integer, default 0,
  seconds) and `transitclock.core.blockactiveForTimeAfterSecs` (integer,
  default -1, seconds; negative means "until the block ends").
- **Two clocks.** Monitoring reads two different clocks and the requirements
  below say which. The *wall clock* is the host's real time. *Core's system
  time* (`02-configuration-and-runtime.md`, "Agency identity, time zone and
  clock") equals the wall clock in live operation but is the time of the
  vehicle report being replayed during playback. The set of currently active
  blocks (used by OPS-017, OPS-019 and OPS-022) is computed from Core's
  system time. Everything else in monitoring uses the wall clock: the age of
  the last AVL report (OPS-016), the reporting interval of the active blocks
  monitor (OPS-022), the quiet window of the CPU monitor (OPS-024), the time
  stamp of a monitoring event (OPS-010) and the time stamp of a metric
  (OPS-028).
- **Predictable vehicle** — a vehicle currently matched to a block. Monitoring
  counts them per block through the vehicle cache
  (`VehicleDataCache.getVehiclesByBlockId`).
- **Database write queue** — the bounded in-memory queue through which Core
  writes high-volume records to the database asynchronously (see
  `02-configuration-and-runtime.md`). Its *level* is the fraction of its
  capacity in use, 0.0 to 1.0.
- **Shaded JAR** — a single self-contained executable Java archive that
  bundles a program and all its dependencies. The Java build produces one per
  operational program.
- **WAR** — a web application archive deployed into a servlet container
  (Tomcat). The Java build produces two: the REST API and the web UI.
- **Sentinel file** — an empty file whose existence records that a set-up step
  has completed, so that re-running a script skips it.

Formatting helpers used in monitor messages (defined in `03-utilities.md`;
repeated here because the message text depends on them):

- `twoDigit(x)` — decimal with exactly two fraction digits and at least one
  integer digit, rounding half to even (Java `DecimalFormat("0.00")`);
  `NaN` renders as `NaN`.
- `percent(x)` — `twoDigit(x × 100)` followed by `%`.
- `memory(n)` — an integer byte count rendered with the largest unit that
  keeps the number below 10 000: start with the unit ` bytes` (with a leading
  space); while the number is ≥ 10 000 and the unit is below TB, integer-divide
  by 1024 and move to the next unit of `KB`, `MB`, `GB`, `TB` (no leading
  space). The number is printed with thousands separators (`,`).

## 3. Requirements

### 3.1 Monitoring: structure and lifecycle

**[OPS-001]** (Extended) A Core process MUST hold at most one agency monitor
per agency id, created on first use and kept until the process exits, so that
each monitor's triggered state persists between monitoring cycles.
*Source: `monitoring/AgencyMonitor.java` `getInstance()`.*

**[OPS-002]** (Extended) An agency monitor MUST contain these monitors, in
this order: AVL feed, Predictability, Database Queue, Active Blocks. When the
process-level property `transitclock.enableSystemMonitoring` equals `true`
(compared case-insensitively), it MUST additionally contain, after those four
and in this order: System Memory, System CPU, System Disk Space, Database.
*Source: `monitoring/AgencyMonitor.java` constructor.*

> **Quirk.** `transitclock.enableSystemMonitoring` is read with
> `System.getProperty` once, when the `AgencyMonitor` class is loaded; it is
> not a registered configuration parameter and does not appear in the
> configuration listing. A reimplementation SHOULD register it as an ordinary
> boolean parameter with default false.

**[OPS-003]** (Extended) The monitor types (display names) MUST be exactly:
`AVL feed`, `Predictability`, `Database Queue`, `Active Blocks`,
`System Memory`, `System CPU`, `System Disk Space`, `Database`. The type is
used in e-mail subjects, in the `type` column of the stored monitoring event,
and in the server-status output.
*Source: `type()` in each monitor class.*

**[OPS-004]** (Extended) The monitoring module
(`org.transitclock.monitoring.MonitoringModule`) is an optional module: it
runs only when listed in `transitclock.modules.optionalModulesList`. When it
runs it MUST:

1. Obtain the agency monitor for the process's agency id.
2. Wait `transitclock.monitoring.secondsBetweenMonitorinPolling` seconds
   before the first monitoring cycle (no cycle runs at start-up).
3. Run one monitoring cycle ("check all", OPS-006).
4. If the cycle returned a non-null error string, log it at error level as
   `MonitoringModule detected problem. <error string>`.
5. Wait until `secondsBetweenMonitorinPolling` seconds have elapsed since the
   start of the cycle just run, then go to step 3. If the cycle itself took
   longer than the interval, log a warning and start the next cycle
   immediately.
6. Catch any error raised by a cycle, log it, and continue; the module never
   exits.

*Source: `monitoring/MonitoringModule.java` `run()`.*

> **Quirk.** The class comment gives the module name as
> `org.transitclock.monitor.MonitoringModule`, which does not exist. The
> correct name is `org.transitclock.monitoring.MonitoringModule`. The
> parameter name `secondsBetweenMonitorinPolling` is misspelled ("Monitorin")
> in the code; existing configuration files use the misspelling, so a
> reimplementation MUST accept it.

**[OPS-005]** (Extended) Monitoring cycles are also run on demand: every call
to the server-status service operation that returns monitor results
(OPS-040) runs a complete monitoring cycle first, with all the side effects
of OPS-007 (stored events, retry delay, e-mails).
*Source: `monitoring/AgencyMonitor.java` `getMonitorResults()`.*

> **Quirk.** There is no locking between the monitoring module's thread and
> on-demand cycles, and none between two on-demand cycles. Two cycles can
> interleave on the same monitor objects, so a transition can be notified
> twice or a stats list can be read while half written. A displayed status
> page therefore both *causes* monitoring (each page load is a cycle, and a
> first-time trigger blocks the request for the retry delay) and can race
> with it. A reimplementation SHOULD serialize cycles per agency and SHOULD
> serve status reads from the result of the most recent cycle rather than
> running a new one.

**[OPS-006]** (Extended) "Check all" MUST evaluate every monitor in order
using OPS-007 and return the concatenation, for each monitor whose evaluation
returned true, of a single space followed by that monitor's full message
(OPS-009). If no monitor returned true it MUST return null (no value), not an
empty string.
*Source: `monitoring/AgencyMonitor.java` `checkAll()`.*

### 3.2 Monitoring: the evaluate-and-notify state machine

Each monitor has one bit of state, `wasTriggered`, initially false. It is not
persisted: it resets when the process restarts.

**[OPS-007]** (Extended) Evaluating a monitor ("check and notify") MUST
perform these steps:

1. Clear the monitor's stats list.
2. Run the monitor's primary check. It returns `isTriggered` and, in most
   branches, sets the monitor's message, value and stats (sections 3.4–3.11).
3. If `isTriggered`, run the monitor's secondary check, giving
   `acceptable`. Otherwise `acceptable` is false. Only the AVL feed monitor
   has a secondary check; for all others `acceptable` is always false.
4. Log the outcome at info level.
5. If `isTriggered` or `wasTriggered`, queue a monitoring event record for
   writing to the database (OPS-010).
6. If `wasTriggered` is false, `isTriggered` is true and `acceptable` is
   false (a new problem):
   1. If `transitclock.monitoring.retryTimeoutSecs` is not 0, sleep that many
      seconds, run the primary check again, and take its result as the new
      `isTriggered`. If it is now false, return false immediately: no
      notification is sent and `wasTriggered` stays false.
   2. Set `wasTriggered` to true.
   3. Send the *error* notification (OPS-011).
7. Otherwise, if `wasTriggered` is true and `isTriggered` is false (the
   problem cleared): set `wasTriggered` to false and send the *OK*
   notification (OPS-011).
8. Return `isTriggered`.

*Source: `monitoring/MonitorBase.java` `checkAndNotify()`.*

**[OPS-008]** (Extended) Notifications MUST be sent only on a transition of
`wasTriggered` (false→true: error; true→false: OK). A monitor that stays
triggered across cycles sends nothing further. There is no reminder or
re-notification interval.
*Source: `monitoring/MonitorBase.java` `checkAndNotify()`.*

Consequences of OPS-007 that a reimplementation must reproduce or
deliberately change:

> **Quirk (acceptable state is reported as triggered).** When the primary
> check is triggered but `acceptable` is true, no notification is sent and
> `wasTriggered` does not change, but the evaluation still returns true. The
> monitor's message therefore appears in the "check all" error string, the
> monitoring module logs it at error level every cycle, and a monitoring
> event with `triggered = true` is written every cycle. For the AVL feed
> monitor this happens all night for an agency with no overnight service. A
> reimplementation MAY instead return false and write the event with
> `triggered = false` in that state; AT-OPS-019 states the Java result.

> **Quirk (suppressed blip still leaves a record).** The monitoring event in
> step 5 is written before the retry in step 6.1. A problem that disappears
> during the retry delay leaves one `triggered = true` event and no matching
> `triggered = false` event, because `wasTriggered` was never set.

> **Quirk (retry skips the hysteresis and the secondary check).** The second
> primary check in step 6.1 runs while `wasTriggered` is still false, so
> monitors with a hysteresis gap use the un-shifted threshold, and the
> secondary check is not re-run.

> **Quirk (retry blocks the caller).** The sleep in step 6.1 happens on the
> calling thread. When the cycle was started by a server-status request, that
> request is delayed by the retry time for every monitor that newly triggers.

> **Quirk (clearing while acceptable).** If `wasTriggered` is true and the
> problem persists but becomes acceptable, nothing happens; the OK
> notification is sent only when the primary check itself stops triggering.

**[OPS-009]** (Extended) A monitor's *full message* is its message, followed
by a single space and its "acceptable" message when an acceptable message has
ever been set. The e-mail body uses the message alone, without the acceptable
message.
*Source: `monitoring/MonitorBase.java` `getMessage()`, `checkAndNotify()`.*

> **Quirk.** The acceptable message is never cleared once set. After the AVL
> feed monitor has once found "no active blocks", every later full message
> for that monitor — in the server-status output, in stored events and in
> the error string — ends with `No currently active blocks so AVL feed
> considered to be OK.`, even when blocks are active and the feed is healthy.
> A reimplementation SHOULD clear the acceptable message at the start of each
> evaluation.

**[OPS-010]** (Extended) The monitoring event queued in OPS-007 step 5 MUST
contain:

| Field | Value |
|---|---|
| `time` | The wall-clock time of the evaluation (real time, not the Core's simulated system time). |
| `type` | The monitor type (OPS-003), at most 40 characters. |
| `triggered` | `isTriggered` as returned by the first primary check of this evaluation. |
| `message` | The full message (OPS-009), truncated to its first 512 characters. |
| `value` | The monitor's numeric value from the primary check; when the monitor has no numeric value (`NaN`), 0.0 is stored. |

The record is written through the asynchronous database write queue, not
synchronously. The table and its key (`time` + `type`) are specified in
`01-domain-model-and-schema.md`.
*Source: `monitoring/MonitorBase.java` `checkAndNotify()`;
`db/structs/MonitoringEvent.java` constructor and `create()`; existing test
`transitclock/src/test/java/org/transitclock/db/structs/MonitoringEventTest.java`.*

> **Quirk.** `MonitoringEvent.getMonitoringEvents()`, the only reader of this
> table in the code base, queries the entity name `MonitorEvent`, which does
> not exist, so it always fails; it has no callers. Monitoring events are
> write-only in the Java system. A reimplementation MAY omit a reader.

**[OPS-011]** (Extended) A notification is one plain-text e-mail:

| Part | Error notification | OK notification |
|---|---|---|
| Subject | `ERROR - <type> - <agencyId>` | `OK - <type> - <agencyId>` |
| Body | The monitor's message (without the acceptable message) as set by the most recent primary check. | Same. |
| To | The monitor's recipients (OPS-012). | Same. |

The e-mail MUST be attempted only when the global recipient parameter
`transitclock.monitoring.emailRecipients` has a value. When it has none, an
error is logged instead and the state machine proceeds exactly as if the
e-mail had been sent.
*Source: `monitoring/MonitorBase.java` `checkAndNotify()`.*

> **Quirk.** When recipients are not configured and the transition is to OK,
> the logged text still says "Could not send ERROR e-mail". Cosmetic; need
> not be copied.

**[OPS-012]** (Extended) The recipients of a monitor's notifications are the
comma-separated addresses in `transitclock.monitoring.emailRecipients`,
except for the AVL feed monitor, whose recipients are
`transitclock.monitoring.avlFeedEmailRecipients`.
*Source: `monitoring/MonitorBase.java` `recipients()`;
`monitoring/AvlFeedMonitor.java` `recipients()`.*

> **Quirk.** The "is anything configured" test in OPS-011 looks only at the
> global parameter. AVL feed notifications therefore go to
> `avlFeedEmailRecipients` (which has a non-empty default,
> `monitoring@transitclock.org`, a mailbox of the original authors) but only
> if `emailRecipients` is also set. A reimplementation SHOULD default
> `avlFeedEmailRecipients` to the value of `emailRecipients` and MUST NOT
> ship a third party's address as a default recipient.

**[OPS-013]** (Extended) E-mail is sent over SMTP using settings read from a
Java-properties file named by `transitclock.utils.emailConfigFile`. The file
holds standard `mail.smtp.*` keys (host, port, TLS settings); the keys
`mail.smtp.user` and `mail.smtp.password` supply the login. The file is read
once per e-mail sender (once per agency monitor). If the file cannot be read,
an error is logged and later sends fail. A send failure is logged at error
level with the subject and body and is not retried; it MUST NOT raise an
error into the monitoring cycle.
*Source: `utils/EmailSender.java`.*

**[OPS-014]** (Extended) The global recipient list is also used, outside
monitoring, for the notification sent when a changed GTFS file is downloaded
(see `04-gtfs-import.md`, "Periodic download of the GTFS feed").
*Source: `monitoring/MonitorBase.java` `recipientsGlobal()`;
`gtfs/GtfsUpdatedModule.java`.*

> **Quirk (log-triggered e-mail is dead).** Several error paths in scope
> (monitoring module failure, archive failure, e-mail send failure) log with
> an "email" marker that used to route the log line to an SMTP log appender.
> That appender has been removed from `logback.xml`, so the marker now has no
> effect. A reimplementation need not implement marker-based e-mail.

### 3.3 Monitoring: stats

**[OPS-015]** (Extended) During a primary or secondary check a monitor MAY
record labelled stats: an ordered list of (label, value) string pairs,
insertion-ordered, with a repeated label replacing the earlier value in
place. The list is cleared at the start of every evaluation (OPS-007 step 1)
and at no other time. After an evaluation without a retry it therefore holds
exactly what that evaluation's primary check (and secondary check, if it ran)
recorded; a branch that records nothing leaves it empty. The second primary
check of a retry (OPS-007 step 6.1) does not clear the list: after a retry
the list holds what the first check recorded, with the value of every label
the second check also recorded replaced in place, followed by any labels only
the second check recorded.
*Source: `monitoring/MonitorBase.java` `addStat()`, `getStats()`,
`checkAndNotify()`.*

> **Quirk.** Because the retry does not clear the list, a label that only the
> first check recorded survives. For example, a Database monitor (OPS-026)
> whose first check raised an error and whose retry succeeded ends the
> evaluation with `Status` = `OK` followed by the `Detail` of the error that
> has gone. A reimplementation SHOULD clear the list before the second check.

The stats each monitor records are listed with the monitor below.

### 3.4 AVL feed monitor

**[OPS-016]** (Extended) Primary check:

1. `age` = current wall-clock time minus the GPS time of the last regular
   (not schedule-based) AVL report processed, in milliseconds. If no report
   has been processed yet the GPS time is taken as 0, so `age` is the current
   epoch time.
2. `ageSecs` = `age` / 1000, integer division.
3. Message: `Last valid AVL report was <ageSecs> secs old while allowable age
   is <allowableNoAvlSecs> secs as specified by parameter
   transitclock.monitoring.allowableNoAvlSecs .` (one line; note the space
   before the final full stop). Value: `ageSecs`.
4. Stats: `Last report` = `<ageSecs> sec ago`; `Allowable age` =
   `<allowableNoAvlSecs> sec`.
5. Triggered when `age` > `allowableNoAvlSecs` × 1000 (strictly greater,
   compared in milliseconds).

*Source: `monitoring/AvlFeedMonitor.java` `avlFeedOutageSecs()`,
`triggered()`.*

> **Quirk.** The code computes the outage length in whole seconds and treats
> 0 as "no outage". With `allowableNoAvlSecs` = 0 and an age of 1–999 ms the
> monitor is not triggered even though the age exceeds the allowance. Not
> reachable with sensible configuration.

> **Quirk.** The age is measured against the real clock, not the Core's
> system time. During playback of historical AVL data the monitor always
> reports a very large age.

**[OPS-017]** (Extended) Secondary check: when there are no currently active
blocks, the problem is acceptable. The monitor then sets the acceptable
message `No currently active blocks so AVL feed considered to be OK.` and
adds the stat `Note` = `No active blocks - AVL gap is OK`.
*Source: `monitoring/AvlFeedMonitor.java` `acceptableEvenIfTriggered()`.*

**[OPS-018]** (Extended) On every primary check the monitor reports the
metric `PredictionLatestAvlReportAgeInSeconds` = `ageSecs` to the metrics
service (section 3.12) as a one-minute average.
*Source: `monitoring/AvlFeedMonitor.java` `avlFeedOutageSecs()`.*

### 3.5 Predictability monitor

**[OPS-019]** (Extended) Primary check:

1. `threshold` = `minPredictableBlocks`; if `wasTriggered`, add
   `minPredictableBlocksGap`.
2. Let `activeBlocks` be the currently active blocks. If there are none:
   message `No currently active blocks so predictability considered to be
   OK.` with no numeric value; stats `Active blocks` = `0`, `Note` =
   `No active blocks - predictability OK`; metric
   `PredictionPredictablePercentageOfBlocks` = 1.0. Skip steps 3 to 6 and
   apply step 7 with `fraction` = 1.0. The result is "not triggered" for
   every `threshold` ≤ 1.0, which includes the defaults (0.50, and 0.75 while
   triggered); it is "triggered" only when the configured values make
   `threshold` exceed 1.0.
3. Otherwise `vehicles` = the sum, over the active blocks, of the number of
   vehicles currently assigned to that block (a block with two vehicles counts
   two; schedule-based vehicles count too). Collect the active blocks that have no vehicle.
4. `adjusted` = max(`vehicles`, `minimumPredictableVehicles`).
   `fraction` = `adjusted` / number of active blocks (floating point; it can
   exceed 1.0).
5. Message: `Predictable blocks fraction=<twoDigit(fraction)>, minimum
   allowed fraction=<twoDigit(minPredictableBlocks)>, active
   blocks=<count>, predictable vehicles=<vehicles>
   (minimumPredictableVehicles=<adjusted>).`
   If `fraction` < `threshold`, append ` Currently active blocks without
   vehicles: ` followed, for each active block without a vehicle, by
   `block=<blockId>, serviceId=<serviceId>; `.
   Value: `fraction`.
6. Stats: `Predictable` = `percent(fraction)`; `Minimum allowed` =
   `percent(minPredictableBlocks)`; `Active blocks` = count;
   `Predictable vehicles` = `<vehicles> (min <minimumPredictableVehicles>)`.
7. Triggered when `fraction` < `threshold`.

*Source: `monitoring/PredictabilityMonitor.java` `fractionBlocksPredictable()`,
`triggered()`.*

> **Quirk.** The text `(minimumPredictableVehicles=…)` prints the *adjusted
> count*, max(vehicles, configured minimum), not the configured minimum. The
> stat `Predictable vehicles` prints the configured minimum. Keep the message
> text if anything parses it; otherwise fix the label.

> **Quirk.** Because of the floor in step 4, with the defaults a monitor
> that is not already triggered cannot trigger while there are six or fewer
> active blocks (3 / 6 = 0.50, which is not below 0.50).

> **Quirk.** The message is truncated to 512 characters when stored
> (OPS-010), so the list of blocks without vehicles is cut off in the
> database for all but small agencies. The e-mail carries the full text.

**[OPS-020]** (Extended) When there are active blocks the monitor reports
these metrics on every primary check: `PredictionActiveBlockCount` =
`adjusted` and `PredictionTotalBlockCount` = number of active blocks (both
immediate scalars), and `PredictablePercentageOfBlocks` = `fraction`
(one-minute average).
*Source: `monitoring/PredictabilityMonitor.java`
`fractionBlocksPredictable()`.*

> **Quirk.** The metric for the fraction has two names:
> `PredictionPredictablePercentageOfBlocks` when there are no active blocks
> and `PredictablePercentageOfBlocks` otherwise. `PredictionActiveBlockCount`
> is not a count of active blocks; it is the adjusted predictable-vehicle
> count. Neither metric is published as a percentage. A reimplementation
> that publishes metrics SHOULD use one name and say what it measures.

### 3.6 Database queue monitor

**[OPS-021]** (Extended) Primary check:

1. If the Core is not initialized, return not triggered without setting a
   message.
2. Read the database write queue's `level` (0.0–1.0) and `size` (items) once,
   so that the message, the stats, the metric and the comparison all use the
   same observation.
3. Message: `Database queue fraction=<twoDigit(level)> while max allowed
   fraction=<twoDigit(maxQueueFraction)>, and items in queue=<size>.`
   Value: `level`.
4. Stats: `Queue level` = `percent(level)`; `Max allowed` =
   `percent(maxQueueFraction)`; `Items queued` = size.
5. Metric `PredictionDatabaseQueuePercentageLevel` = `level` (one-minute
   average).
6. `threshold` = `maxQueueFraction`; if `wasTriggered`, subtract
   `maxQueueFractionGap`. Triggered when `level` > `threshold` (strictly).

*Source: `monitoring/DatabaseQueueMonitor.java` `triggered()`.*

> **Quirk.** The Java write logger has several internal queues; the level and
> size reported are those of the prediction queue only
> (`DataDbLogger.queueLevel()`), on the stated assumption that it is the
> largest. A reimplementation with a different queue layout SHOULD report the
> fullest queue.

### 3.7 Active blocks monitor

**[OPS-022]** (Extended) The active blocks monitor never triggers and never
sets a message or stats. When more than 60 seconds have passed (measured from the
monitor's creation and then from its last report) it reports the metric
`PercentageActiveBlockCount` = (number of currently active blocks) /
(number of blocks in the loaded configuration), or 0 when there are no active
blocks, as an immediate scalar formatted as a percentage.
*Source: `monitoring/ActiveBlocksMonitor.java` `triggered()`.*

Its server-status entry therefore has the type `Active Blocks`, no message
(null) and no stats.

### 3.8 System memory monitor

**[OPS-023]** (Extended) Primary check:

1. Read the operating system's free physical memory in bytes. If it cannot
   be read, return not triggered without setting a message.
2. Message: `Free physical memory is <memory(free)> while the limit is
   <memory(availableFreePhysicalMemoryThreshold)>.` Value: `free`.
3. Stats: `Free` = `memory(free)`; `Minimum` =
   `memory(availableFreePhysicalMemoryThreshold)`.
4. `threshold` = `availableFreePhysicalMemoryThreshold`; if `wasTriggered`,
   add `availableFreePhysicalMemoryThresholdGap`. Triggered when
   `free` < `threshold`.

*Source: `monitoring/SystemMemoryMonitor.java` `triggered()`.*

"Free physical memory" is the operating system's count of unused RAM
(`OperatingSystemMXBean.getFreeMemorySize()`), which on Linux excludes
reclaimable page cache and is therefore normally small. This is why the
default threshold is only 10 MiB.

> **Porting note.** In Go, read `MemFree` from `/proc/meminfo` on Linux to
> match the Java value. `MemAvailable` is the more meaningful number; if a
> reimplementation uses it, the default threshold should be reconsidered and
> the change documented.

### 3.9 System CPU monitor

**[OPS-024]** (Extended) Primary check:

1. If the wall-clock time of day in the process default time zone is less
   than 12 minutes after midnight, return not triggered without setting a
   message. Core sets the process default time zone to the agency's time zone
   at start-up (`02-configuration-and-runtime.md`, "Agency identity, time zone
   and clock"), so inside Core this is agency-local time. (Log files are
   rotated and compressed at midnight, which always spikes the CPU.)
2. Read the system-wide recent CPU load as a fraction 0.0–1.0. If it cannot
   be read, return not triggered without setting a message.
3. If the reading is ≥ `cpuThreshold`, sleep 1 second and take a second
   reading. If the second reading cannot be read, return not triggered
   without setting a message. Otherwise use the mean of the two readings.
4. Message: `CPU load is <twoDigit(load)> while limit is
   <twoDigit(cpuThreshold)>.` Value: `load`.
5. Stats: `CPU load` = `percent(load)`, or `N/A` when the load is negative
   (the platform reports a negative number when no sample is available yet);
   `Limit` = `percent(cpuThreshold)`.
6. `threshold` = `cpuThreshold`; if `wasTriggered`, subtract
   `cpuThresholdGap`. Triggered when `load` ≥ `threshold`.

*Source: `monitoring/SystemCpuMonitor.java` `triggered()`; existing test
`transitclock/src/test/java/org/transitclock/monitoring/SystemCpuMonitorTest.java`.*

> **Quirk.** In the 12-minute window after midnight the check returns "not
> triggered" with the previous message still in place. If the monitor was
> triggered at 23:59, an OK e-mail is sent in the first cycle after midnight
> whose body is the stale "CPU load is … while limit is …" text, and if the
> load is still high an ERROR e-mail follows at 00:12. A reimplementation
> SHOULD make the quiet window leave the state unchanged instead.

### 3.10 System disk space monitor

**[OPS-025]** (Extended) Primary check:

1. Read the usable space, in bytes, of the file system mounted at `/`.
2. Message: `Usable disk space is <memory(usable)> while the minimum limit is
   <memory(usableDiskSpaceThreshold)>.` Value: `usable`.
3. Stats: `Usable` = `memory(usable)`; `Minimum` =
   `memory(usableDiskSpaceThreshold)`.
4. `threshold` = `usableDiskSpaceThreshold`; if `wasTriggered`, add
   `usableDiskSpaceThresholdGap`. Triggered when `usable` < `threshold`.

*Source: `monitoring/SystemDiskSpaceMonitor.java` `triggered()`.*

> **Quirk.** Only the root file system is checked, regardless of where logs
> or the database live. A reimplementation SHOULD make the path configurable
> with default `/`.

### 3.11 Database monitor

**[OPS-026]** (Extended) Primary check, against the agency's database, using
the single-column test table `DbTest` (see `01-domain-model-and-schema.md`):

1. Delete all rows of the test table.
2. Insert one row with id 999. If the write reports failure: message
   `Could not write DbTest object to database.`, stat `Status` =
   `Write failed`, triggered.
3. Read all rows. If none come back: message `Could not read DbTest objects
   from database.`, stat `Status` = `Read failed`, triggered.
4. If any of steps 1–3 raises a database error: message `Problem accessing
   database. <detail>` where `<detail>` is the error's message or, when it
   has none, the error's type name; stats `Status` = `Error`, `Detail` =
   `<detail>`; triggered.
5. Otherwise: message `Successfully read and wrote to database.`, stat
   `Status` = `OK`, not triggered.

The monitor has no numeric value (stored as 0.0) and no hysteresis.
*Source: `monitoring/DatabaseMonitor.java` `triggered()`;
`db/structs/DbTest.java`.*

### 3.12 Metrics service (CloudWatch)

The metrics service is a process-wide publisher of numeric metrics to Amazon
CloudWatch. It is used by the monitors above and by four other components
(listed in OPS-030).

**[OPS-027]** (Extended) The metrics service is enabled only when all four of
these process-level properties are non-blank: `transitclock.environmentName`
(used as the CloudWatch namespace), `transitclock.cloudwatch.awsAccessKey`,
`transitclock.cloudwatch.awsSecretKey`, `transitclock.cloudwatch.awsEndpoint`
(the CloudWatch endpoint URL). Otherwise it logs one warning at start-up and
publishes nothing.
*Source: `monitoring/CloudwatchService.java` constructor.*

**[OPS-028]** (Extended) A metric is submitted with a name, a value, a type
(`SCALAR`, `SUM`, `AVERAGE`, `COUNT`, `MIN`, `MAX`), a reporting interval
(a count and a unit of `IMMEDIATE`, `MINUTE`, `HOUR`, `DAY`) and a
"format as percent" flag. A null value is ignored.

- A `SCALAR` metric with unit `IMMEDIATE` is queued individually. Once a
  minute up to 1000 queued values are published, each as its own datum.
- Any other metric is accumulated under its name. Once a minute, for each
  name whose reporting interval has elapsed since it was last published, the
  accumulated values are reduced according to the type (mean, count, sum,
  minimum, maximum), published as one datum, and cleared. An `AVERAGE` with
  no accumulated values publishes nothing and is looked at again a minute
  later. A `COUNT` or a `SUM` with no accumulated values publishes 0. A name
  is considered only after its first submission.
- A datum has the metric name, the current time, the value, and the unit
  `Count`; when "format as percent" is set the value is multiplied by 100 and
  the unit is `Percent`.
- A publish failure is logged and otherwise ignored.

*Source: `monitoring/CloudwatchService.java` `saveMetric()`,
`PublishIndividualMetricsTask`, `PublishSummaryMetricsTask`;
`utils/MathUtils.java`.*

> **Quirk.** A `MIN` or `MAX` metric whose interval has elapsed with no
> accumulated values ends the whole once-a-minute pass at that point, so the
> names that come after it in the (unordered) iteration are not published in
> that minute. The maximum is computed starting from 0, so the `MAX` of
> values that are all negative is 0. No caller in the Java system submits a
> `MIN`, `MAX`, `COUNT` or `SUM` metric (OPS-030), so none of this is
> reachable today. A reimplementation SHOULD publish nothing for an empty
> `MIN` or `MAX`, carry on with the other names, and compute a true maximum.

**[OPS-029]** (Extended) Submitting a metric MUST be cheap, MUST NOT block,
and MUST NOT fail the caller, whether or not the metrics service is enabled.
When the service is disabled, submitted values MUST be discarded.
*Source: derived from the callers' expectations; the Java code violates this,
see the quirk below.*

> **Quirk (likely bug: unbounded growth and eventual failure when
> disabled).** The Java service accumulates submitted values whether or not
> it is enabled, but drains them only when enabled. With CloudWatch not
> configured — the default, and the case in the shipped Docker deployment —
> (a) every non-scalar metric's value list grows without bound; two values
> are appended per processed AVL report (`PredictionProcessingTimeInMillis`,
> `PredictionTotalLatencyInMillis`), so a busy Core leaks memory steadily for
> as long as it runs; and (b) immediate scalars go into a queue of capacity
> 100 000 whose insert raises an error when full, so once roughly 100 000
> scalar submissions have been made, every further scalar submission throws.
> The predictability and active-blocks monitors submit scalars on every
> cycle, so after that point each monitoring cycle fails part-way through,
> and the server-status service fails with it. In addition the accumulation
> lists are mutated from several threads without synchronization. A
> reimplementation MUST NOT copy any of this; OPS-029 states the required
> behavior.
>
> **Security note.** A reimplementation MUST NOT log the CloudWatch access key
> or secret key.

**[OPS-030]** (Extended) The complete set of metrics the Java system submits.
The last two rows are submitted only by the Legacy Amazon SQS AVL module
(`custom/aws/AvlSqsClientModule`, OPS-090) and exist only when that module is
configured:

| Metric name | Type / interval | Percent | Submitted by | Value |
|---|---|---|---|---|
| `PredictionLatestAvlReportAgeInSeconds` | AVERAGE / 1 MINUTE | no | AVL feed monitor | Age of last AVL report, seconds |
| `PredictionPredictablePercentageOfBlocks` | AVERAGE / 1 MINUTE | no | Predictability monitor, no active blocks | 1.0 |
| `PredictablePercentageOfBlocks` | AVERAGE / 1 MINUTE | no | Predictability monitor | `fraction` (OPS-019) |
| `PredictionActiveBlockCount` | SCALAR / IMMEDIATE | no | Predictability monitor | `adjusted` (OPS-019) |
| `PredictionTotalBlockCount` | SCALAR / IMMEDIATE | no | Predictability monitor | Number of active blocks |
| `PredictionDatabaseQueuePercentageLevel` | AVERAGE / 1 MINUTE | no | Database queue monitor | Queue level 0.0–1.0 |
| `PercentageActiveBlockCount` | SCALAR / IMMEDIATE | yes | Active blocks monitor | Active blocks / all blocks |
| `PredictionProcessingTimeInMillis` | AVERAGE / 1 MINUTE | no | AVL processor, per AVL report | Processing time, ms |
| `PredictionTotalLatencyInMillis` | AVERAGE / 1 MINUTE | no | AVL processor, per AVL report | Wall clock minus AVL GPS time, ms |
| `PredictionLatestConfigRev` | SCALAR / IMMEDIATE | no | GTFS import | Configuration revision |
| `PredictionLatestTravelTimesRev` | SCALAR / IMMEDIATE | no | GTFS import | Travel-times revision |
| `PredictionLatestTravelTimeRev` | SCALAR / IMMEDIATE | no | Travel-time update | Travel-times revision |
| `PredictionTravelTimesForTripsCount` | SCALAR / IMMEDIATE | no | GTFS import, travel-time update | Row count, or -1 when unknown |
| `PredictionTravelTimesForTripsExpectedCount` | SCALAR / IMMEDIATE | no | GTFS import | Expected row count |
| `PredictionTravelTimesForTripsOriginalCount` | SCALAR / IMMEDIATE | no | GTFS import | Original row count |
| `TravelTimeTotal`, `TravelTimeMatched`, `TravelTimeUnmatched`, `TravelTimeInvalid` | SCALAR / IMMEDIATE | no | Travel-time update | Counts of travel-time sets |
| `PredictionTotalQueueLatencyInMillis`, `PredictionSQSQueueLatencyInMillis`, `PredictionAvlQueueLatencyInMillis`, `PredictionForwarderProcessingLatencyInMillis`, `PredictionForwarderSendLatencyInMillis` | AVERAGE / 1 MINUTE | no | SQS AVL module, per received AVL report | The total, SQS, AVL, forwarder-processing and forwarder-send latency carried with the report, ms; each is submitted only when the report has that figure |
| `PredictionReceiveQueueSize`, `PredictionDeserializeQueueSize`, `PredictionAckQueueSize`, `PredictionArchiveQueueSize` | SCALAR / IMMEDIATE | no | SQS AVL module, on each pass of its status loop | Number of items in the module's receive, deserialize, acknowledge and archive queues |

*Source: `monitoring/*.java`; `core/AvlProcessor.java` `processAvlReport()`;
`gtfs/GtfsData.java` `updateMetrics()`;
`core/travelTimes/TravelTimesProcessor.java` `updateMetrics()`,
`reportStatus()`; `custom/aws/AvlSqsClientModule.java`.*

The GTFS import and travel-time update programs are short-lived; their
metrics are queued and the process exits, so whether they are ever published
depends on the process living for up to a minute afterwards.
**Unverified** — see section 7.

### 3.13 Server-status service

**[OPS-040]** (Extended) Each Core exposes a server-status service with three
operations:

| Operation | Behaviour | Result |
|---|---|---|
| `get` | Runs a monitoring cycle (OPS-005), then collects every monitor's result in agency-monitor order. | A list of monitor results. |
| `monitor` | Runs a monitoring cycle ("check all", OPS-006). | The error string, or null when nothing is triggered. |
| `getCurrentServerTime` | None. | The Core's system time (the simulated time during playback), as an instant. |

A monitor result has: `type` (OPS-003); `message` (the full message, OPS-009;
null for a monitor that has never set one); `stats` (the ordered label→value
map of OPS-015; never null, possibly empty).
*Source: `ipc/servers/ServerStatusServer.java`;
`monitoring/MonitorResult.java`; `ipc/data/IpcServerStatus.java`.*

The `monitor` operation has no caller in this repository. The transport is
specified in `10-service-interfaces.md`.

**[OPS-041]** (Extended) The REST command `command/serverStatus` (see
`11-rest-api.md`) returns the `get` result as a document with the attribute
`agencyId` and a list `serverMonitor`, each element having the attribute
`type` and the message as its value. The stats are not included in the REST
output. The web UI's status and dashboard pages call the service directly
and do display the stats (see `13-web-ui-and-reports.md`).
*Source: `transitclockApi/.../api/data/ApiServerStatus.java`,
`ApiServerMonitor.java`; `transitclockApi/.../api/rootResources/TransitimeApi.java`
`getServerStatus()`.*

### 3.14 PID file

**[OPS-042]** (Extended) On start-up, before connecting to the database, Core
MUST write its operating-system process id, as decimal text with no trailing
newline, to the file `<transitclock.core.pidDirectory><agencyId>.pid`
(plain string concatenation: the directory value must end with a path
separator), creating parent directories as needed and truncating an existing
file. An I/O error while writing the file is logged and does not stop start-up
(RUN-051 and its quirk for a path without a directory). The
file is not removed on exit (a reimplementation MAY remove it, RUN-076).
*Source: `monitoring/PidFile.java`; `applications/Core.java` `main()`;
`configData/CoreConfig.java` `transitclock.core.pidDirectory`.*

> **Quirk.** The shipped Docker configuration sets
> `transitclock.core.pidDirectory=/var/run/transitclock` with no trailing
> slash, so the file written is `/var/run/transitclock1.pid` for agency `1` —
> directly in `/var/run` rather than in the directory created for it, where
> the container's non-root user normally has no write permission, so the
> write fails and is logged. A reimplementation SHOULD join the directory and
> file name with a path join.

### 3.15 Maintenance: archiving old log files

Core writes its log files into one directory per day,
`<transitclock.logging.dir>/<agencyId>/core/<yyyy>/<MM>/<dd>/` (see
`02-configuration-and-runtime.md`, "Logging"). The archive job moves whole
day-directories to Amazon Glacier (cold object storage in which each uploaded
object, an *archive*, lives in a named *vault* and is identified by an opaque
*archive id*) once they contain a file older than a configured age.

**[OPS-050]** (Extended) The archive module
(`org.transitclock.maintenance.ArchiveOldFilesModule`) is an optional module.
When it runs it MUST repeat forever:

1. Compute `target` = `transitclock.maintenance.timeToArchive` parsed as
   `HH:MM:SS` (or `HH:MM`) into seconds after midnight, and `now` = the
   current wall-clock time as seconds after midnight in the agency's time
   zone. Sleep `target − now` seconds, plus 86 400 when `now` > `target`.
2. Run the archive pass (OPS-051).
3. Catch any error or fatal condition from steps 1–2, log it at error level
   as `Error when archiving old files for agencyId=<id>.`, and continue with
   step 1.

*Source: `maintenance/ArchiveOldFilesModule.java` `run()`,
`sleepTillAppropriateTime()`.*

> **Quirk.** The sleep is computed from clock time of day, so on a day with
> a daylight-saving transition the pass runs an hour early or late. If a pass
> finishes within the same second it started at exactly `target`, it runs
> again immediately. Harmless; a reimplementation MAY schedule by "next
> occurrence of local time T".

**[OPS-051]** (Extended) An archive pass MUST archive
(`logFileBaseDir`, `logFileSubDir`, `daysTillFilesArchived`) into the vault
`awsVaultName`, and then, only when `awsVaultName2` is set, archive
(`logFileBaseDir`, `logFileSubDir2`, `daysTillFilesArchived2`) into the vault
`awsVaultName2`. Both use the region `awsRegion` and the vault-log directory
`logDirForInventoryFile`. (All names are parameters under
`transitclock.maintenance.`; see section 4.)
*Source: `maintenance/ArchiveOldFilesModule.java` `archiveLogFiles()`.*

The second archive exists so that small, important logs (GTFS imports,
travel-time updates) can be kept online longer and found more easily than
the bulky Core logs.

**[OPS-052]** (Extended) Archiving (`baseDir`, `subDir`, `daysOld`) MUST
proceed as follows. `baseDir` is given a trailing `/` if it lacks one. A file
is *old* when its last-modified time is earlier than (time the archive call
started) − `daysOld` × 24 h. Starting at the directory `baseDir + subDir`,
process a directory `D`:

1. If `D` does not exist, log an error and stop processing `D`.
2. For each entry of `D`, in the order the file system lists them: if it is
   a directory, process it recursively (this procedure); if it is a file and
   it is old, compress it (OPS-053) and remember that `D` has an old file.
3. If `D` had at least one old file, archive the directory (OPS-054).
4. If `D` is now empty, delete `D`.

*Source: `maintenance/OldFileFinder.java` `recursivelyHandleDirectory()`;
`maintenance/ArchiveOldFiles.java`.*

Step 4 is what removes the month and year directories once all their day
directories have been archived. It also removes the starting directory
itself if it becomes empty.

> **Quirk.** `baseDir` must be an absolute path that contains no symbolic
> link. The path of a directory relative to `baseDir` (used for the zip
> entry names of OPS-054) is obtained by dropping the first
> length-of-`baseDir` characters from the directory's absolute path (for the
> starting directory) or from its canonical path, with symbolic links
> resolved (for every directory below it). With a relative `baseDir`, or one
> reached through a symbolic link, the wrong characters are dropped and the
> zip step works on a path that does not exist. A reimplementation SHOULD
> compute the relative path properly.

**[OPS-053]** (Extended) Compressing an old file: if the file is not empty
and its name does not end in `.gz`, `.tar` or `.zip`, replace it with a gzip
copy named `<name>.gz` and delete the original. Other old files are left as
they are.
*Source: `maintenance/ArchiveOldFiles.java` `handleOldFile()`, `gzipFile()`;
`utils/Gzip.java`.*

> **Quirk.** The code means to give the `.gz` file the original's
> last-modified time but reads that time after deleting the original, so the
> `.gz` file's time is set to the epoch (1970-01-01). The only effect is that
> the file is certainly "old" on any later pass. A reimplementation SHOULD
> preserve the real modification time.

**[OPS-054]** (Extended) Archiving a directory `D` that has an old file:

1. Create the zip file `D/dir.zip` containing every file under `D`,
   recursively (not only the old ones), each stored under its path relative
   to `baseDir` (for example `mbta/core/2014/12/20/core.log.gz`). A file
   whose full path equals the zip file's own path is skipped. If the zip
   cannot be created, log an error and leave `D` untouched.
2. Upload the zip to the vault with the description from OPS-055. If the
   upload fails (no archive id is returned), leave `D` untouched, including
   the zip file.
3. Record the upload in the vault log (OPS-057).
4. Delete everything inside `D`, recursively, including the zip file and any
   sub-directories.

*Source: `maintenance/ArchiveOldFiles.java` `handleDirectoryWithOldFile()`,
`createZipFile()`, `deleteFiles()`; `utils/Zip.java`.*

The invariant: a file is deleted only after an archive id has been obtained
for a zip that contains it. The Java steps keep it only if nothing is written
under `D` between steps 1 and 4, which holds for the dated log directories. A
reimplementation SHOULD delete exactly the files it put in the zip.

> **Quirk.** Because sub-directories are processed before step 3 of OPS-052
> and the zip in OPS-054 is recursive, a directory that directly contains one
> old file takes all its remaining (possibly recent) sub-directories into the
> same archive and deletes them. With the standard layout (files only in day
> directories) this does not arise.

> **Quirk.** After a failed upload `dir.zip` stays in the directory. On the
> next pass it is not old (so it alone does not cause archiving) and is
> skipped when building the new zip; the new zip overwrites it.

**[OPS-055]** (Extended) The archive description is derived from the zip
file's path by counting `/` characters:

1. Replace every `\` in the path by `/`.
2. Find the fourth `/` counting backwards from the end of the path. Take the
   text after it up to, but not including, the last `/` of the path. If the
   path has fewer than four `/` characters, take the whole path instead.
3. Replace every `/` in that text by `-`.

The path the program passes in is `baseDir` (which ends in `/`, OPS-052),
then `/`, then the directory's path relative to `baseDir`, then `/dir.zip`;
it therefore always contains a doubled `/` after the base directory, for
example `/Logs//mbta/core/2014/12/20/dir.zip`. For a directory three or more
levels below `baseDir` the result is its last three directory names joined
by `-`: `2014-12-20` in the example.
*Source: `maintenance/ArchiveOldFiles.java` `getDate()`, `createZipFile()`;
`utils/Zip.java` `zip(inputDirectory, subDirectory, outputFileName)`.*

> **Quirk.** Because separators are counted, not names, the doubled `/`
> shows in the description of a directory fewer than three levels below
> `baseDir`: `/Logs//mbta/core/dir.zip` gives `-mbta-core` and
> `/Logs//mbta/dir.zip` gives `Logs--mbta`. With the standard layout
> (`<agencyId>/core/<yyyy>/<MM>/<dd>`) only the agency, `core`, year and
> month directories are that shallow, and they are archived only if a file
> lies directly in them. A reimplementation SHOULD use the last three names
> of the relative path, or the whole relative path when it has fewer.

**[OPS-056]** (Extended) Uploading to Glacier: use the AWS default credential
chain (environment variables, system properties, credentials file, instance
role) and the endpoint `https://glacier.<region>.amazonaws.com`. Upload the
file to the named vault with the description. If the vault does not exist,
create it and retry the upload once. Return the archive id on success; on any
client or file error, log it and return no id.
*Source: `maintenance/AwsGlacier.java` constructor and `upload()`.*

**[OPS-057]** (Extended) After each successful upload, append one line to the
text file `<logDirForInventoryFile>/<vaultName>_vault_log.txt` (creating
parent directories as needed):

```
<vaultName>, <description>, <archiveId>\n
```

This file is the only local index from date to archive id; reading a vault's
inventory back from Glacier takes hours. Failure to write it is logged and
does not undo the upload or stop the deletion in OPS-054.
*Source: `maintenance/AwsGlacierArchiver.java` `addToArchiveLog()`,
`upload()`.*

**[OPS-058]** (Legacy) Two stand-alone programs exist for manual use; neither
has a shaded JAR.

- `org.transitclock.maintenance.AwsGlacierArchiver` — arguments
  `<fileName> <description> <region> <vaultName> <logDirectory>`. Uploads one
  file (OPS-056, OPS-057). Exit status 0 on success and −1 (255) when no
  archive id was returned.
- `org.transitclock.maintenance.AwsGlacierInventoryRetriever` — arguments
  `<vaultName> <outputDirectory>`. In the fixed region `us-west-2`: creates
  an SQS queue and an SNS topic both named `glacier`, starts a Glacier
  inventory-retrieval job that notifies the topic, polls the queue (sleeping
  5 minutes when it is empty) until the job's completion message arrives,
  writes the job output to `<outputDirectory>/<vaultName>_inventory.json`,
  and then deletes the subscription, topic and queue.

`AwsGlacier.download(vaultName, archiveId, outputFileName)` retrieves one
archive; it is reachable only from a hard-coded test `main`.
*Source: `maintenance/AwsGlacierArchiver.java` `main()`;
`maintenance/AwsGlacierInventoryRetriever.java`; `maintenance/AwsGlacier.java`.*

**[OPS-059]** (Legacy) Two shell scripts shipped as resources document how
the original hosted service archived other data. They hard-code
`/home/ec2-user` paths, Tomcat 7 and region `us-west-2`, and call
`AwsGlacierArchiver`. They are not run by anything in the repository.

- `scripts/dbArchive.sh <agencyId> <daysOld> <dbHost> <dbUser> <dbPassword>
  <logDir>` — PostgreSQL only. With `cutoff` = today's date minus `daysOld`
  days, for each of the tables `avlReports` (`time`), `arrivalsDepartures`
  (`time`), `matches` (`avltime`), `predictionAccuracy`
  (`arrivalDepartureTime`), `predictions` (`creationTime`) and
  `vehicleEvents` (`time`): export the rows whose listed column is earlier
  than `cutoff` to a gzip-compressed CSV with header; delete those rows; then
  reclaim disk space without blocking writers by renaming the table aside,
  creating an empty table of the same shape under the original name,
  `VACUUM FULL` on the renamed table, swapping the names back, copying in
  the rows written meanwhile, and dropping the temporary table. Finally tar
  the CSV files and upload the tar to the vault `<agencyId>-dbData` with the
  description `cutoff` (`YYYY-MM-DD`). Any failed SQL statement aborts the
  script with a non-zero status.
- `scripts/tomcatLogfilesArchive.sh <daysOld>` — zips (moving) Tomcat log
  files whose age in whole 24-hour periods (the fraction dropped) is greater
  than `daysOld`, that is, files at least `daysOld` + 1 days old, and uploads the zip to the vault
  `tomcat-logs` with the description `up to <cutoff>`.

*Source: `transitclock/src/main/resources/scripts/dbArchive.sh`,
`tomcatLogfilesArchive.sh`.*

**[OPS-060]** (Extended) The Java system has no built-in retention for the
high-volume database tables (AVL reports, matches, predictions, arrivals and
departures, prediction accuracy, vehicle events, monitoring events): they
grow without bound unless an operator runs something like `dbArchive.sh`. A
reimplementation SHOULD provide a retention command that deletes (optionally
after exporting) rows older than a cutoff from those tables, and MUST
document the growth if it does not.
*Source: absence of any such code; `scripts/dbArchive.sh` as the historical
practice.*

### 3.16 Command-line programs in this section

General rules for all Java programs here: configuration parameters are read
from JVM system properties (`-Dname=value`) and, where a `-c` option exists,
from the named configuration file (see `02-configuration-and-runtime.md`).
Database access uses `transitclock.db.dbType`, `transitclock.db.dbHost`,
`transitclock.db.dbName`, `transitclock.db.dbUserName`,
`transitclock.db.dbPassword` and `transitclock.hibernate.configFile`
(see `01-domain-model-and-schema.md` and `02-configuration-and-runtime.md`).
An uncaught error prints a stack trace and ends the process with status 1.
An explicit `exit(-1)` is seen by the shell as status 255.

#### SchemaGenerator

**[OPS-070]** (Core) There MUST be a way to create, from nothing but the
program itself, the complete schema of (a) an agency database and (b) the web
database, as SQL text for PostgreSQL that can be reviewed and applied with a
standard client. The Java system does this with `SchemaGenerator`, which
derives the SQL from the persistence annotations; the resulting tables,
columns, keys and indexes are specified in `01-domain-model-and-schema.md`.
*Source: `applications/SchemaGenerator.java`; `docs/setup.md` §4.*

**[OPS-071]** (Extended) `SchemaGenerator` synopsis:

```
SchemaGenerator -p <package> -o <outputDirectory>
```

| Option | Required | Meaning |
|---|---|---|
| `-p`, `--hibernatePackagePath` | yes | Java package whose entity classes define the schema: `org.transitclock.db.structs` (agency database) or `org.transitclock.db.webstructs` (web database). |
| `-o`, `--outputDirectory` | yes | Directory to write the SQL files into. |

It needs no database connection and no configuration parameters. For each of
the dialects PostgreSQL, Oracle and MySQL, in that order, it:

1. Collects every top-level class on the class path whose fully qualified
   name starts with the package string.
2. Generates "create" DDL for those entity classes, statements terminated by
   `;`, into `<outputDirectory>/ddl_<dialect>_<package with "." replaced by
   "_">.sql`, where `<dialect>` is `postgres`, `oracle` or `mysql`. For
   example `ddl_postgres_org_transitclock_db_structs.sql`.
3. Removes from the file every line containing `drop table` or
   `drop sequence` together with the line that follows it, and every line
   containing both `alter table` and `drop`.
4. Verifies that the file exists and contains the text `create table`
   (case-insensitive); otherwise fails with an error whose message contains
   `produced no 'create table' statement`.

Exit status: 0 on success; 255 when option parsing fails (usage is printed);
1 when generation fails for any dialect, in which case files for earlier
dialects have already been written and later dialects are not attempted.
*Source: `applications/SchemaGenerator.java` `main()`, `generate()`,
`trimCruftFromFile()`, `verifyDdlWritten()`, `getClasses()`; existing test
`transitclock/src/test/java/org/transitclock/applications/SchemaGeneratorTest.java`.*

> **Quirk.** The usage text names the program
> `java -jar generateDatabaseSchema.jar`; the JAR is `SchemaGenerator.jar`.
> The code also defines an HSQLDB dialect that `main` never generates.

> **Quirk.** A run into a directory that already holds the DDL files
> **appends** to them (observed: 36 `create table` statements after one run, 72
> after two). Applying such a file fails at the second copy of the first table.
> The runbooks always generate into a fresh or sentinel-guarded directory. A
> reimplementation SHOULD replace the files.

> **Quirk (shaded JAR).** `SchemaGenerator.jar` is built, but the project's
> documentation says it fails when run with `java -jar` because of a
> class-loading problem in the merged archive, and every runbook instead runs
> the class through Maven from the `transitclock` module directory:
> `mvn exec:java -Dexec.mainClass=org.transitclock.applications.SchemaGenerator
> -Dexec.args="-o <dir> -p <package>"`. This is why the `tools` container
> image carries the full source tree, Maven and the dependency cache. The
> failure itself is **Unverified** (section 7). A Go reimplementation has no
> equivalent problem; see the porting notes.

> **Quirk (stale documentation).** `docs/setup.md` "Troubleshooting" says
> that the Oracle pass aborts with `Could not load requested class :
> org.hibernate.dialect.Oracle10gDialect`. The code now names
> `org.hibernate.dialect.OracleDialect`, and `SchemaGeneratorTest` passes for
> Oracle, so that entry is obsolete.

> **Porting note.** The example persistence configuration sets
> `hibernate.hbm2ddl.auto=update`, so a Java process also creates missing
> tables and adds missing columns when it starts. The generated DDL is still
> the reference schema. See `01-domain-model-and-schema.md`.

#### DbTest

**[OPS-072]** (Extended) `DbTest` takes no arguments. It queries the agency
database for AVL reports with time ≥ now and < now (an empty range), and when
the query returns a list (even empty) logs `Successfully connected to the
database!` at info level. If the query raises an error it logs
`Error occurred when trying to access database for dbName=<name>. <message>`
at error level.
*Source: `applications/DbTest.java` `main()`.*

> **Quirk.** The exit status is 0 whether or not the connection worked, and
> when the query fails inside the data layer (which catches the database
> error and returns no list) `DbTest` itself logs nothing. Success can be
> told only from the log line. `DbTest` has no shaded JAR. A reimplementation
> SHOULD exit non-zero when the database cannot be reached or the schema is
> missing.

#### CreateWebAgency

**[OPS-073]** (Core) `CreateWebAgency` registers an agency with the API tier.
Synopsis (seven positional arguments, all required):

```
CreateWebAgency <agencyId> <hostName> <dbName> <dbType> <dbHost> <dbUserName> <dbPassword>
```

| Argument | Meaning |
|---|---|
| `agencyId` | The agency id, as used in API URLs and as `transitclock.core.agencyId` of the Core. |
| `hostName` | The host name at which the API tier reaches that agency's Core. |
| `dbName`, `dbType`, `dbHost`, `dbUserName`, `dbPassword` | How the web tier's report queries reach the agency's database. `dbType` is `postgresql` or `mysql`. |

Behaviour: build a web agency record with `active` = true and the password
stored encrypted (see `11-rest-api.md`, "Request validation, API keys and web agencies"); print
`Storing WebAgency [agencyId=<…>, hostName=<…>, active=true, dbName=<…>,
dbType=<…>, dbHost=<…>, dbUserName=<…>, dbEncryptedPassword=<…>]` to standard
output; insert the record into the web database.

Which database receives the record is decided by the ordinary connection
rules of `02-configuration-and-runtime.md`, "Database connection
configuration", with `web` as the name supplied by the caller:

- the database name is the value of `transitclock.db.dbName` when that
  parameter is set, and the literal `web` only when it is unset;
- server, type and credentials are `transitclock.db.dbHost`, `dbType`,
  `dbUserName` and `dbPassword`;
- if the database configuration file itself supplies a connection URL, that
  URL is used as it is and neither the name nor the host nor the type has
  any effect.

The program reads no configuration file: it has no `-c` option and does not
process `transitclock.configFiles`, so these parameters reach it only as
system properties (`-D`). An operator MUST therefore run it either without
`transitclock.db.dbName` (the web database then has to be named `web`) or
with `transitclock.db.dbName` set to the web database's name. Run with
`transitclock.db.dbName` set to an agency database's name, it stores the
record in that database, and the API tier does not find the agency. (If
that database has no web agency table the insert fails, unless the database
configuration file has schema mode `update`, as the shipped example has, in
which case the table is first created there.)

Exit status: 255 with a usage message on standard error when fewer than six
arguments are given; 1 on any failure to store; 0 on success. An agency id
that is already registered is such a failure: the record is inserted, never
updated, the insert violates the primary key, the error leaves `main()`
uncaught and nothing is changed.
*Source: `applications/CreateWebAgency.java` `main()`;
`db/webstructs/WebAgency.java` `store()`, `toString()`;
`db/hibernate/HibernateUtils.java` `getSessionFactory()`,
`createSessionFactory()`. The database-name rule and the duplicate-id
outcome were confirmed by running the program against a scratch HSQLDB
database.*

> **Quirk.** The argument-count check is `length <= 5`, so exactly six
> arguments pass the check and then fail with an array-index error (status 1)
> when the seventh is read. The usage text numbers the arguments wrongly
> (`dbName = args[1]` and so on). With eight or more arguments the extra ones
> are ignored. A reimplementation MUST reject every argument count other than
> seven, or use named flags and reject a missing one.

> **Quirk.** `web` is a hard-coded fallback that only this program has.
> `CreateAPIKey` and the API tier take the web database's name from
> `transitclock.db.dbName` alone and fail when it is unset (OPS-074). The
> repository's `docs/setup.md` says that `CreateWebAgency` ignores
> `transitclock.db.dbName` and always writes to a database named `web`; that
> is not what the code does. A reimplementation SHOULD use one explicit
> setting for all three.

> **Quirk.** There is no command to update, deactivate or delete a web
> agency; operators edit the table with SQL. The API tier caches the
> registry (see `11-rest-api.md`).

#### CreateAPIKey

**[OPS-074]** (Core) `CreateAPIKey` creates an API key. Synopsis:

```
CreateAPIKey [-c <configFile>] -n <name> -u <url> -e <email> -p <phone> -d <description>
```

| Option | Required | Meaning |
|---|---|---|
| `-c`, `--config` | no | Configuration file to load before anything else. |
| `-n`, `--name` | yes | Application name. |
| `-u`, `--url` | yes | Application URL. |
| `-e`, `--email` | yes | Contact e-mail address. |
| `-p`, `--phone` | yes | Contact phone number. |
| `-d`, `--description` | yes | Free-text description. |
| `-h`, `--help` | no | Declared; has no dedicated handling (see quirk). |

Behaviour: generate and store a new key through the API key manager (key
format, uniqueness and storage are specified in `11-rest-api.md`, "Request
validation, API keys and web agencies"), then print this line to standard output, as the last line the
program writes there on success:

```
ApiKey [applicationName=<name>, key=<key>, applicationUrl=<url>, email=<email>, phone=<phone>, description=<description>]
```

When `-c` is given, the configuration loader writes its own lines to
standard output first: `Processing configuration file <name>`, and for a
properties file one `Setting property name <name> to value <value>` line per
property that was not already set (RUN-007 in `02-configuration-and-runtime.md`, "Configuration sources and
precedence"). Standard output is therefore not the key line alone, which is
why OPS-075 takes the last matching line.

The key is stored in the database named by `transitclock.db.dbName`, which
MUST be set to the web database (`web`), by `-D` or in the `-c` file. There
is no fallback name.
*Source: `applications/CreateAPIKey.java` `main()`;
`db/webstructs/ApiKey.java` `toString()`;
`config/ConfigFileReader.java` `processConfig(String)`,
`readPropertiesConfigFile()`.*

**[OPS-075]** (Core) The output line of OPS-074 is a machine interface:
`quickstart.sh` extracts the key as the text between `key=` and the next
comma on the last matching line of standard output. A reimplementation MUST
either keep this line format or provide a documented way to print the key
alone (and update the script).
*Source: `quickstart.sh` step 8.*

> **Quirk.** `CreateAPIKey` always exits with status 0. When a required
> option is missing, or the key cannot be stored, it prints a stack trace and
> the usage to standard output and still exits 0; `-h` takes the same path
> ("All arguments required"). Without `transitclock.db.dbName` the connection
> URL ends in `/null` and the store fails. The usage names the program
> `java -jar createApiKey.jar`. A reimplementation MUST exit non-zero on
> failure and SHOULD print diagnostics to standard error so that the key line
> is the only standard output.

#### AvlReportsFromDbToCsv

**[OPS-076]** (Extended) `AvlReportsFromDbToCsv` exports stored AVL reports
to a CSV file suitable for editing by hand and replaying through the batch
CSV AVL module (see `05-avl-ingestion.md`). Synopsis:

```
AvlReportsFromDbToCsv <fileName> <beginTime> <endTime> [<vehicleId>] [<whereClause>]
```

- Before anything else the process default time zone is set from
  `transitclock.core.timezone` (string, no default) when that is set.
- `beginTime` and `endTime` are parsed by trying these formats in order and
  taking the first that parses: `MM-dd-yyyy HH:mm:ss.SSS z`,
  `MM-dd-yyyy HH:mm:ss.SSS`, `MM-dd-yyyy HH:mm:ss z`, `MM-dd-yyyy HH:mm:ss`,
  `MM-dd-yyyy HH:mm`, `MM-dd-yyyy`, then the platform default short
  date-time format. Formats without a zone use the process default zone. A
  value that fits none prints a stack trace and exits with status 255.
- Reports with `time` ≥ `beginTime` and < `endTime` are read from the agency
  database, restricted to `vehicleId` when it is given and non-empty.
  `whereClause`, when given, is appended verbatim to the query after a space
  (for example `AND speed > 0`); it is query-language text over the AVL
  report entity, not validated.
- The file is created (with parent directories), replacing any existing
  file, encoded UTF-8, lines ending with `\n`, with this header and one line
  per report in the order the database returned them:

```
vehicleId,time,justTime,latitude,longitude,speed,heading,assignmentId,assignmentType
```

| Column | Format |
|---|---|
| `vehicleId` | As stored. No quoting or escaping is applied to any column. |
| `time` | GPS time as `MM-dd-yyyy HH:mm:ss.SSS z` in the process default time zone, for example `06-20-2016 11:50:00.000 EDT`. |
| `justTime` | The same instant as `HH:mm:ss`. |
| `latitude`, `longitude` | Decimal degrees with exactly five fraction digits. |
| `speed` | Metres per second with one fraction digit; empty when there is no speed (`NaN`). |
| `heading` | Degrees with one fraction digit; empty when there is no heading (`NaN`), or when AVL-041 suppresses it because the speed is below `transitclock.avl.minSpeedForValidHeading`. |
| `assignmentId` | As stored; empty when null. |
| `assignmentType` | The assignment type's enumeration name (see `05-avl-ingestion.md`); empty when null. |

*Source: `applications/AvlReportsFromDbToCsv.java`; `avl/AvlCsvWriter.java`;
`utils/csv/CsvWriterBase.java`; `utils/Time.java` `parse()`;
`db/structs/AvlReport.java` `getAvlReportsFromDb()`;
`utils/TimeZoneSetter.java`.*

> **Quirk.** No sort order is requested, so row order is whatever the
> database returns. Fewer than three arguments, or a failed query, ends in an
> uncaught error (status 1). The `whereClause` argument is concatenated into
> the query, which is acceptable only because this is an operator tool. This
> program has no shaded JAR.

#### ConvertGtfsRtToCsvFile

**[OPS-077]** (Extended) `ConvertGtfsRtToCsvFile` converts GTFS-realtime
VehiclePositions data into the CSV format of OPS-076. It takes no arguments
and is driven by four parameters:

| Parameter | Type, default | Meaning |
|---|---|---|
| `transitclock.avl.gtfsRealtimeFeedURIs` | string list separated by `;`, default none | Absolute URIs (such as `file:///data/vp.pb` or an `http(s)` URL) of VehiclePositions feeds to read, opened as in AVL-072. In Java a plain path without a scheme is an error that is logged, and that entry gives no reports. A reimplementation MAY accept a plain path. |
| `transitclock.avl.csvFileOutputDir` | string, default `/Users/Mike/gtfsRealtimeData/csv` | Output directory. |
| `transitclock.avl.timeZoneStr` | string, default empty | Time zone name (such as `America/New_York`) for the `time` and `justTime` columns; empty means the process default zone. |
| `transitclock.avl.offsetForMapOfChina` | boolean, default false | When true, latitude and longitude are shifted by the China map offset (see `03-utilities.md`, "Map offset for China") before being written. |

For each URI in turn: read every vehicle position and convert it to an AVL
report exactly as the GTFS-realtime AVL module does (see
`05-avl-ingestion.md`); group the reports by vehicle id, keeping feed order
within a vehicle; write one file `<csvFileOutputDir>/<vehicleId>.csv` per
vehicle with the header and columns of OPS-076.
*Source: `applications/ConvertGtfsRtToCsvFile.java`.*

> **Quirk.** Files are opened for overwrite once per URI, so when several
> URIs contain the same vehicle only the last URI's data for that vehicle
> survives. With no URIs configured the program fails with a null reference.
> The default output directory is a developer's home directory. No shaded
> JAR. A reimplementation SHOULD append across URIs and require the
> parameters.

#### OffsetGtfsLocsForChina

**[OPS-078]** (Legacy) `OffsetGtfsLocsForChina` rewrites the coordinates in a
GTFS directory between true WGS 84 and the offset datum used by street maps
of China ("Mars coordinates"), so that stops and shapes line up with the map
in debugging tools. Synopsis: `OffsetGtfsLocsForChina [-back] <gtfsDirectory>`.

- Without `-back`: write `shapes.txt` and `stops.txt` with every coordinate
  transformed WGS 84 → offset into the directory `<gtfsDirectory>_mapOffset`,
  and copy `agency.txt`, `calendar.txt`, `fare_attributes.txt`,
  `fare_rules.txt`, `frequencies.txt`, `routes.txt`, `stop_times.txt` and
  `trips.txt` there unchanged (a file that is missing or already present in
  the target is skipped silently).
- With `-back`: copy `<gtfsDirectory>/shapes.txt` and `stops.txt` to
  `shapes.txt_old` and `stops.txt_old`, then rewrite them in
  `<gtfsDirectory>` from the files in `<gtfsDirectory>_mapOffset` with every
  coordinate transformed offset → WGS 84.

The transform is specified in `03-utilities.md`, "Map offset for China".
*Source: `applications/OffsetGtfsLocsForChina.java`.*

> **Quirk.** The copy list names `calendarDates.txt`, which is not a GTFS
> file name, so `calendar_dates.txt` is never copied; nor are
> `transfers.txt`, `feed_info.txt` or any other file not listed. The output
> directory is therefore not always a complete feed. With no arguments the
> program fails with an array-index error.

### 3.17 Consolidated table of executable entry points

**[OPS-080]** (Core) The operational programs of the system are the eight for
which the build produces a shaded JAR (all in the `transitclock` module,
package `org.transitclock.applications`, output `transitclock/target/<JAR>`).
A reimplementation MUST provide an equivalent of each one marked Core.

| Program (JAR) | Tier | Purpose | Required system properties | Arguments | Owning section |
|---|---|---|---|---|---|
| `Core` (`Core.jar`) | Core | The long-running engine for one agency: ingests vehicle locations, matches, predicts, serves the remote interfaces. | `transitclock.core.agencyId`; `transitclock.configFiles`; database properties (agency database). | `[-configRev <rev>]` use this configuration revision instead of the active one; `-h`/`--help` print usage, exit 0. Option parse error: exit 255. | `02-configuration-and-runtime.md` |
| `GtfsFileProcessor` (`GtfsFileProcessor.jar`) | Core | Imports a GTFS feed into the agency database as a new revision; `-storeNewRevs` makes it the active one. | `transitclock.core.agencyId`; database properties (agency database). | `-c <configFile>`; one of `-gtfsZipFileName`, `-gtfsUrl`, `-gtfsDirectoryName`; `-storeNewRevs`; tuning options. | `04-gtfs-import.md` |
| `UpdateTravelTimes` (`UpdateTravelTimes.jar`) | Extended | Recomputes travel times from historical arrivals and departures and stores them as a new travel-times revision. | `transitclock.core.agencyId`; `transitclock.configFiles`; database properties (agency database). | `<startDate> [<endDate>]`; one argument means a single day. Dates are read by the general date parser (`03-utilities.md`, "Parsing dates and date-times"), which accepts `M/d/yy` and `MM-dd-yy` with a two- or four-digit year; write them as `MM-dd-yyyy`. Exit status: 255 when a date cannot be parsed; 1 when no argument is given (array-index error before the database is opened); 0 after a commit, including the run that finds no history and stores no new revision. When processing fails, the transaction is rolled back and the error leaves `main()` uncaught and the process ends with status 1 (observed). | `09-travel-times-and-prediction-accuracy.md` |
| `ScheduleGenerator` (`ScheduleGenerator.jar`) | Extended | Generates `stop_times.txt` schedule times from historical arrivals and departures. | `transitclock.core.agencyId`; database properties (agency database). | `-gtfsDirectoryName <dir>`, `-b <MM-dd-yyyy>`, `-f <fraction>` required; `-e`, `-allowableFromMean`, `-allowableFromOriginal`, `-allowableEarly`, `-allowableLate`, `-updateFirstStopOfTrip`, `-h` optional. Exit status: 0 with the usage text for `-h`, for an option that cannot be parsed (including a missing required option) and for an unset agency id; 255 for an option value that is not acceptable (the cases are listed in the owning section). | `09-travel-times-and-prediction-accuracy.md` |
| `RmiQuery` (`RmiQuery.jar`) | Extended | Command-line client for a running Core's remote interfaces. | Either `transitclock.rmi.rmiHost`, or database properties for the web database so that the host is looked up in the web agency registry. | `-a <agencyId>` and `-c <command>` required (`vehicles`, `preds`, `routeConfig`, `config`, `activeBlocks`, `resetVehicle`); `-r`, `-s`, `-v`, `-lat`, `-lon`, `-blockId`, `-serviceId`, `-tripId`, `-h` optional. Exit status: 0 with the usage text for `-h`, for options that cannot be parsed and for an unknown command (preceded by `Command "<command>" is not valid.`). | `10-service-interfaces.md` |
| `SchemaGenerator` (`SchemaGenerator.jar`) | Core (OPS-070) | Writes schema-creation SQL. | None. | `-p <package> -o <dir>` | This section, OPS-071 |
| `CreateWebAgency` (`CreateWebAgency.jar`) | Core | Registers an agency in the web database. | `transitclock.db.dbType`, `dbHost`, `dbUserName`, `dbPassword`; `transitclock.hibernate.configFile`; `transitclock.db.dbName` either unset (the database `web` is used) or set to the web database's name. All as `-D` properties; no configuration file is read. | Seven positional arguments. | This section, OPS-073; semantics in `11-rest-api.md` |
| `CreateAPIKey` (`CreateAPIKey.jar`) | Core | Creates an API key in the web database. | As `CreateWebAgency`, except that `transitclock.db.dbName` MUST be set to the web database's name (`web`); it may also come from the `-c` file. | `[-c <file>] -n -u -e -p -d` | This section, OPS-074; semantics in `11-rest-api.md` |

"Database properties" means `transitclock.db.dbType`, `dbHost`, `dbName`
(when unset, the agency id is used as the database name, with the exceptions
of the quirk under RUN-052), `dbUserName`,
`dbPassword`, and `transitclock.hibernate.configFile`. This is not the
`<db props>` abbreviation of section 3.23, which leaves `dbName` out.
*Source: `transitclock/pom.xml` shade executions `shade-UpdateTravelTimes`,
`shade-Core`, `shade-SchemaGenerator`, `shade-ScheduleGenerator`,
`shade-GtfsFileProcessor`, `shade-RmiQuery`, `shade-CreateAPIKey`,
`shade-CreateWebAgency`; `main()` of each class.*

> **Quirk.** `README.md`, `BUILD.md` and `transitclock/README.md` say that
> every `main` class under `org.transitclock.applications` has a shaded JAR.
> Four do not: `DbTest`, `AvlReportsFromDbToCsv`, `ConvertGtfsRtToCsvFile`,
> `OffsetGtfsLocsForChina`. They must be run with an explicit class path
> (`java -cp Core.jar <class>`).

**[OPS-081]** (Extended) Other operator-usable entry points without a shaded
JAR:

| Class | Tier | Purpose | Arguments |
|---|---|---|---|
| `applications.DbTest` | Extended | Database connectivity check (OPS-072). | none |
| `applications.AvlReportsFromDbToCsv` | Extended | Export AVL reports to CSV (OPS-076). | `<file> <begin> <end> [<vehicleId>] [<clause>]` |
| `applications.ConvertGtfsRtToCsvFile` | Extended | Convert GTFS-realtime vehicle positions to CSV (OPS-077). | none (parameters) |
| `applications.OffsetGtfsLocsForChina` | Legacy | Shift GTFS coordinates for maps of China (OPS-078). | `[-back] <gtfsDir>` |
| `maintenance.AwsGlacierArchiver` | Legacy | Upload one file to Glacier (OPS-058). | `<file> <description> <region> <vault> <logDir>` |
| `maintenance.AwsGlacierInventoryRetriever` | Legacy | Download a Glacier vault inventory (OPS-058). | `<vault> <outputDir>` |
| `gtfs.HttpGetGtfsFile` | Extended | Download a GTFS zip for an agency (see `04-gtfs-import.md`). | `<agencyId> <url>` |
| `db.webstructs.ApiKeyManager` | Legacy | Older form of `CreateAPIKey`: five positional arguments (name, URL, e-mail, phone, description); prints the same line; exit 255 unless exactly five arguments. | positional |
| `db.webstructs.WebAgency` | Legacy | Duplicate of `CreateWebAgency` with the same positional arguments. | positional |
| `worldbank.gtfsRtExample.GtfsRealtimeExample` | Legacy | Stand-alone example that turns rows of an AVL database into a GTFS-realtime VehiclePositions file (see `12-realtime-feeds-and-commands.md`). | `[-polling <secs>] [-useTestData] [-outputHumanReadable] [-h]` |
| `custom.mbta.GenerateMbtaBlockInfo` | Legacy | See OPS-090. | `<date> <days> <gtfsDir>` |
| `custom.missionBay.GtfsFromNextBus` | Legacy | See OPS-090. | none (parameters) |
| `custom.sfmta.delayTimes.SfmtaTrackerDataProcessor` | Legacy | See OPS-090. | `<intersectionsFile> <locationsFile>` |
| `transitclockIntegration`: `playback.PlaybackModule` | Extended (test support) | Replays an AVL CSV trace against a GTFS directory through a real Core (see `15-end-to-end-acceptance.md`). | `[<gtfsDir> <avlCsv>]` |

*Source: `main()` of each class.*

**[OPS-082]** (Legacy) Every other `main` method in the code base is a
developer scratch harness with hard-coded inputs and no operational role. A
reimplementation MUST NOT treat any of them as a required program. For
completeness they are, by module:

- `transitclock`: `avl.AmigoCloudAvlModule`, `avl.GtfsRealtimeModule`,
  `avl.NextBusAvlModule`, `avl.TranslocAvlModule`, `avl.WorkwaveAvlModule`,
  `avl.ZonarAvlModule`, `core.predAccuracy.NextBusPredictionAccuracyModule`,
  `gtfs.GtfsUpdatedModule` and the `custom/**` AVL modules listed in OPS-090
  (each starts that one module for debugging); `avl.AvlExecutor`,
  `avl.NmeaGpsLocation`, `avl.TaipGpsLocation`, `avl.calAmp.Report`,
  `avl.socket.Client`, `avl.socket.Server`,
  the three `core.dataCache.**.DwellTimeModelCache` classes,
  `core.dataCache.PredictionDataCache`,
  `core.holdingmethod.HoldingTimeGeneratorDefaultImpl`,
  `core.predictiongenerator.bias.ExponentialBiasAdjuster`,
  `core.predictiongenerator.bias.LinearBiasAdjuster`,
  `core.predictiongenerator.kalman.KalmanPrediction`,
  `core.predictiongenerator.scheduled.dwell.DwellAverage`,
  `core.travelTimes.TravelTimesProcessor`, `db.GenericCsvQuery`,
  `db.hibernate.DataDbLogger`, `db.structs.Block`, `db.structs.Route`,
  `db.structs.Vector`, `gtfs.DbConfig`, `gtfs.Test`, `ipc.data.IpcVehicle`,
  `ipc.jms.JMSTest`, `ipc.jms.JMSWrapper`, `ipc.rmi.ClientFactory`,
  `ipc.rmi.HelloClient`, `ipc.rmi.HelloServer`, `logging.LoggingTest`,
  `maintenance.ArchiveOldFiles`, `maintenance.AwsGlacier`,
  `misc.HibernateTest`, `monitoring.AgencyMonitor`,
  `monitoring.CloudwatchService`, `statistics.Statistics`,
  `utils.ChinaGpsOffset`, `utils.EmailSender`, `utils.Geo`,
  `utils.OrderedCollection`, `utils.Time`, `utils.Zip`,
  `utils.threading.ThreadTest`.
- `transitclockApi`: `api.rootResources.DateParam`,
  `api.rootResources.DateTimeParam`.
- `transitclockWebapp`: `reports.ChartGenericJsonQuery`,
  `reports.GenericJsonQuery`, `reports.PredAccuracyIntervalQuery`,
  `reports.PredAccuracyRangeQuery`.
- `transitclockBarefootClient`: `App` (prints messages from a ZeroMQ
  subscription on `tcp://localhost:1234`).
- `transitclockTraccarClient`: `GetPositions` (lists positions from a Traccar
  server at `http://127.0.0.1:8082/api`).

*Source: search for `public static void main` across all modules.*

### 3.18 Agency-specific code (`custom/**`)

**[OPS-090]** (Legacy) Everything under `custom/` is specific to one agency,
vendor or experiment. None of it is referenced by the rest of the code base:
each class is activated only by naming it in configuration (an AVL module or
prediction-accuracy module in `transitclock.modules.optionalModulesList`, or
the arrival/departure generator class parameter) or by running its `main`.
There are no tests for any of it. A reimplementation MAY omit all of it; the
extension points it plugs into (the module interface, the polling AVL module
base, the prediction-accuracy module base, the arrival/departure generator)
are specified in their own sections and are what must be preserved.

"Polling AVL module" below means a subclass of the base that fetches a URL on
the AVL polling interval and turns the response into AVL reports (see
`05-avl-ingestion.md`). "NextBus AVL module" is the standard module for the
NextBus XML vehicle-locations feed, a discontinued commercial service.

| Class (under `custom/`) | What it does | Plugs into | Tier |
|---|---|---|---|
| `DbAvlReader` | Every `transitclock.avl.pollingRateMsec` (30 000 ms) runs a configurable SQL query (`transitclock.avl.dbQuery`) against a separate JDBC database (`transitclock.avl.dbUrl`) and turns each row (id, vehicle id, timestamp, latitude, longitude) into an AVL report with source `db`. Exits at once if no URL is configured. | Module; hands reports to the ingestion filter on its own worker pool (AVL-213). | Legacy |
| `SiriLikeModule` | Once a second fetches, for each of a hard-coded list of Utah Transit Authority routes, a SIRI-style VehicleMonitoring XML document and turns each vehicle into an AVL report (source `UTASIRI`) assigned by trip id. The base URL is fixed in the source. | Module; hands reports to the ingestion filter on its own worker pool (AVL-215). | Legacy |
| `aws/AvlSqsClientModule` | Receives AVL messages from an Amazon SQS queue (`transitclock.avl.sqsUrl`, `sqsKey`, `sqsSecret`), decodes them with a pluggable unmarshaller class (`transitclock.avl.unmarshaller`), optionally keeps only listed vehicle ids, processes them on a bounded thread pool, deletes acknowledged messages, optionally republishes raw messages to an SNS topic for archiving, and reports latency metrics to the metrics service. | Module; hands reports to the ingestion filter on its own worker pool (AVL-212). | Legacy |
| `aws/SqsMessageUnmarshaller` | Interface: turn one SQS message into an AVL report wrapper; turn an AVL report into a message string. | Used by `AvlSqsClientModule`. | Legacy |
| `aws/WmataAvlTypeUnmarshaller` | Unmarshaller for WMATA's JSON AVL messages (`vehicleid`, `latitude`, `longitude`, `avlDate`, `heading`, `averageSpeed` in feet per second converted to m/s, `blockAlpha` as block assignment, forwarder timestamps). | Default unmarshaller of `AvlSqsClientModule`. | Legacy |
| `aws/AvlReportWrapper` | An AVL report plus the latencies measured along the SQS path. | Data holder. | Legacy |
| `barefoot/BarefootAVLModule` | Subscribes over ZeroMQ to a Barefoot map-matching server (`transitclock.avl.barefoot.subscribe.server`, `.port`), for each update takes the last candidate road position whose probability is above `…subscribe.minprobability` (0.1) and whose point differs from the one last taken for that vehicle (AVL-188; not the most probable), and emits it as an AVL report with source `Barefoot`. | Polling AVL module (overrides the fetch loop). Uses the `transitclockBarefootClient` module's ZeroMQ dependency. | Legacy |
| `bullrunner/BullrunnerPlaybackModule` | "Throw away" module (its own description) that replays archived University of South Florida Bull Runner vehicle positions from a web archive from a configured start time on (the configured end time is never read), for developing Kalman predictions on frequency-based service. | Polling AVL module. | Legacy |
| `georgiaTech/GeorgiaTechAvlModule` | Reads Georgia Tech shuttle GPS data from a TCP socket (`transitclock.avl.georgiaTechFeedDomainName`, `georgiaTechFeedPort`) instead of polling a URL; assigns vehicles by block id. | AVL module (socket reader). | Legacy |
| `gtt/GTTAvlModule` | Polls a hard-coded Georgia Tech Trolley JSON position URL; keeps vehicles on the "red" route or in `transitclock.gtt.vehiclesonredroute`; builds the timestamp from today's date plus the feed's time of day; source `GTT`. Used for a holding-time trial. | Polling AVL module. | Legacy |
| `gtt/GTTCsvAvlModule` | Replays every CSV file in `transitclock.gtt.csvfolder` (sorted by name; columns: date-time at index 1, vehicle id at 2, longitude at 3, latitude at 4), setting the Core's system time to each report's time, optionally pacing in real time. | Module; calls the AVL processor directly (playback). | Legacy |
| `irishrail/GtfsRtAvlModule` | A copy of the standard GTFS-realtime AVL module that splits its URI on commas and stamps reports with source `gtfsrt`. It re-declares the parameter `transitclock.avl.gtfsRealtimeFeedURI` with a different default. | GTFS-realtime AVL module subclass. | Legacy |
| `lametro/LametroNextBusAvlModule` | NextBus AVL module that strips leading zeros from block ids so they match LA Metro's GTFS. | NextBus AVL module (block-id hook). | Legacy |
| `lametro/LametroRailNextBusAvlModule` | NextBus AVL module that takes the NextBus agency name from `transitclock.custom.lametro.agencyNameForLametroRailFeed`, so that bus and rail feeds can run side by side. | NextBus AVL module (agency-name hook). | Legacy |
| `mbta/BusLocAvlModule` | Polls the MBTA "BusLoc" enhanced vehicle-positions JSON (`transitclock.avl.mbtaBusLocFeedUrl`), optionally only one test route (`transitclock.avl.testroute`, default `77`), assigning by block id. | Polling AVL module. | Legacy |
| `mbta/HighFreqAvlModule` | Polls the MBTA v3 API vehicles endpoint for a fixed list of vehicle ids (`transitclock.avl.feedUrl`), assigning by trip id. | Polling AVL module. | Legacy |
| `mbta/KeolisAvlModule` | Polls the Keolis JSON feed for MBTA commuter rail (`transitclock.avl.mbtaCommuterRailFeedUrl`), corrects the feed's GPS time by `transitclock.mbta.keolisFeedAvlTimeOffset` hours (5), assigns by trip short name. | Polling AVL module. | Legacy |
| `mbta/MbtaCommuterRailAvlModule` | Polls the older MBTA commuter-rail feed, whose positions are in TAIP GPS sentence format; assigns by trip short name (AVL-207). | Polling AVL module. | Legacy |
| `mbta/MbtaNextBusAvlModule` | NextBus AVL module that replaces `_` with `-` in block ids to match MBTA's GTFS. | NextBus AVL module (block-id hook). | Legacy |
| `mbta/MbtaPredictionAccuracyModule` | Fetches MBTA's own predictions from the MBTA v2 API (`transitclock.predAccuracy.externalPredictionApiUrl`, `transitclock.predAccuracy.apiKey`) and stores them so they are scored against actual arrivals alongside TransitClock's. | Prediction-accuracy module (external predictions reader; see `09-travel-times-and-prediction-accuracy.md`). | Legacy |
| `mbta/GenerateMbtaBlockInfo` | Offline tool: reads one or more days of stored AVL data to infer which block each trip belongs to and writes a supplemental `trips.txt` carrying block ids. Arguments: date, number of days, GTFS directory. | GTFS preparation tool (supplement file for the importer). | Legacy |
| `missionBay/MissionBayAvlModule` | NextBus AVL module that also batches every AVL report to the SFMTA shuttle-telemetry API. | NextBus AVL module (report hook). | Legacy |
| `missionBay/ArrDepGeneratorMissionBayImpl` | Arrival/departure generator that, for a hard-coded stop (`calcream` → SFMTA stop 6694), pairs each departure with the same vehicle's arrival within 10 minutes and posts the stop event to the SFMTA API. | Arrival/departure generator class (see `07-arrivals-departures-headways-holding.md`). | Legacy |
| `missionBay/SfmtaApiCaller` | HTTP client for the SFMTA commuter-shuttle API: posts batched telemetry and stop events with basic authentication (`transitclock.sfmta.*` parameters). Registers two parameters under the same name `transitclock.sfmta.telemetryUrl`. | Used by the two classes above. | Legacy |
| `missionBay/GtfsFromNextBus` | Offline tool: builds GTFS files for an agency from the NextBus configuration and schedule API (`transitclock.gtfs.*` parameters). | GTFS preparation tool. | Legacy |
| `missionBay/MissionBayConfig` | Hand-written stop and path lists for the Mission Bay shuttle routes, used by `GtfsFromNextBus` where the API lacked the data. | Data for `GtfsFromNextBus`. | Legacy |
| `nyc/BusTimeSiriAvlModule` | Polls the NYC MTA BusTime SIRI VehicleMonitoring XML feed (at a fixed URL) and emits AVL reports assigned by block id. | XML polling AVL module. | Legacy |
| `sfmta/MuniNextBusAvlModule` | NextBus AVL module that strips leading zeros from block ids to match SFMTA's GTFS. | NextBus AVL module (block-id hook). | Legacy |
| `sfmta/delayTimes/SfmtaTrackerDataProcessor`, `Intersection`, `IntersectionMatcher`, `Loc` | One-off experiment: from a file of intersections and a file of GPS points, estimates the time buses lose at four-way stops (for the 71-Haight route). Arguments: intersections file, locations file. | Stand-alone analysis; no connection to the pipeline. | Legacy |
| `swordsexpress/SwordsExpressAvlModule` | Polls a hard-coded Swords Express (Ireland) JSON array feed; source `Swords Express`; no assignment. | Polling AVL module. | Legacy |
| `traccar/TraccarAVLModule` | Logs in to a Traccar GPS-tracking server (`transitclock.avl.traccar.baseurl`, `.email`, `.password`) through a client generated from Traccar's Swagger description, lists positions, and emits AVL reports keyed by device name or id (source `transitclock.avl.traccar.source`). | Polling AVL module. Uses the `transitclockTraccarClient` module. | Extended |
| `traccar/TraccarBarefootAVLModule` | Extends the Traccar module to forward each position to a Barefoot map-matching server (`transitclock.avl.barefoot.server`, `.port` default 1235) instead of processing it; `BarefootAVLModule` then reads the matched result. | Polling AVL module. | Legacy |
| `vta/VtaAcsAvlModule` | Polls a text file exported by VTA's Orbital ACS system (`transitclock.avl.vta.url`), one vehicle per line, assigning by block id. | Polling AVL module. | Legacy |
| `wexfordcoach/WexfordCoachAvlModule` | Polls a hard-coded Wexford Coach (Ireland) JSON feed (`Name`, `Latitude`, `Longitude`, `Time`); source `Wexford Coach`; no assignment. | Polling AVL module. | Legacy |

*Source: each class under `custom/`; repository-wide search for references.*

> **Quirk.** `SwordsExpressAvlModule`, `WexfordCoachAvlModule` and
> `GTTAvlModule` pass heading and speed to the AVL report constructor in
> swapped positions; both are "no value", so nothing observable results.
> `SiriLikeModule` logs under another class's logger name. `DbAvlReader` and
> `AvlSqsClientModule` reuse the JMS parameter names
> `transitclock.avl.jmsNumThreads` and `transitclock.avl.jmsQueueSize`.

> **Security note.** A reimplementation of any module in this table MUST read
> keys, tokens and passwords from configuration and MUST NOT have a built-in
> value for them.

**[OPS-091]** (Extended) The two generic hooks that the agency-specific
NextBus subclasses rely on — "transform the block id from the feed before
using it as the assignment" and "send every AVL report to an additional
sink" — are the only reusable ideas in `custom/`. A reimplementation that
wants agency-specific fix-ups SHOULD offer them as configuration on its
standard AVL modules (for example a block-id rewrite rule) rather than as
subclasses. Not required for conformance.
*Source: `custom/sfmta/MuniNextBusAvlModule.java`,
`custom/mbta/MbtaNextBusAvlModule.java`,
`custom/missionBay/MissionBayAvlModule.java`.*

### 3.19 World Bank code (`worldbank/**`)

**[OPS-095]** (Legacy) `worldbank/` holds one sub-package, `gtfsRtExample`, a
self-contained teaching example written for World Bank projects. It does not
use Core.

| Class | Role |
|---|---|
| `GtfsRealtimeExample` | `main`: reads vehicle rows and writes a GTFS-realtime VehiclePositions file; options `-polling <seconds>`, `-useTestData`, `-outputHumanReadable`, `-h`/`-help` (prints usage, exit 0). Detailed in `12-realtime-feeds-and-commands.md`. |
| `ConfigurableParameters` | Compile-time constants: output file name, connection settings for a MySQL AVL database, and the two SQL queries (batch and polling). Editing this file and recompiling is the only way to configure the example. |
| `DataFetcher` | Runs the queries over JDBC (with a variant that drops duplicate reports) or fabricates test data. |
| `VehicleData` | One row: vehicle id, licence plate, latitude, longitude, time, route id, speed, heading. |

*Source: `worldbank/gtfsRtExample/*.java`, `worldbank/package-info.java`.*

### 3.20 Build and packaging

**[OPS-100]** (Extended) The Java system is one Maven multi-module build
(group `TheTransitClock`, version `3.0.0-SNAPSHOT`) compiled for Java 21
(`--release 21` in every module). Modules and their dependencies on each
other:

| Module directory | Artifact | Packaging | Depends on | In default build |
|---|---|---|---|---|
| `transitclock` | `transitclockCore` | jar + 8 shaded JARs | `transitclockBarefootClient`, `transitclockTraccarClient` | yes |
| `transitclockApi` | `transitclockApi` | war, final name `api.war` | `transitclockCore` (excluding the AWS SDK and the two client modules) | yes |
| `transitclockWebapp` | `transitclockWebapp` | war, final name `web.war` | `transitclockCore` | yes |
| `transitclockTraccarClient` | same | jar; sources generated from `src/main/resources/swagger.json` (Swagger codegen 2.1.6, Java, Jersey 2, Joda time) | — | yes |
| `transitclockBarefootClient` | same | jar; carries the ZeroMQ (`jeromq`) dependency | — | yes |
| `coverage-report` | same | pom; produces only the aggregate coverage report | `transitclockCore` and the two clients | yes |
| `transitclockPipelineTests` | same | jar (tests only) | `transitclockCore` | no — profile `include-pipeline-tests` or `run-all-tests` |
| `transitclockIntegration` | same | jar (tests and playback support) | `transitclockCore` | no — profile `include-integration-tests` or `run-all-tests` |

*Source: `pom.xml`; each module `pom.xml`.*

> **Quirk.** `CLAUDE.md` says "Hibernate 5.5"; the build uses Hibernate ORM
> 6.5.3 with the Jakarta namespaces, Jersey 3.1.7, Servlet 6.1, logback 1.3.14
> with SLF4J 2.0. `transitclock/pom.xml` still carries an unused, malformed
> property `hibernate.version` = `5.4..Final`. The root `pom.xml` profile
> `skip-integration-tests` is empty; it exists only as the default-active
> placeholder.

**[OPS-101]** (Extended) Build commands and their effects in the Java system
(a Go project needs the equivalents of the first three):

| Command (repository root) | Effect |
|---|---|
| `mvn install -DskipTests` | Builds every default module: the eight shaded JARs in `transitclock/target/`, `transitclockApi/target/api.war`, `transitclockWebapp/target/web.war`. |
| `mvn verify` | Builds and runs all unit tests of the default modules, the web UI's JavaScript tests, and writes coverage reports. (`mvn test` alone is not sufficient: the reactor needs packaged artifacts.) |
| `mvn -pl transitclock test -Dtest=<Class>` | One module, one test class. |
| `mvn -pl transitclockPipelineTests -am -P include-pipeline-tests test` | Pipeline tests: a real Core against an in-memory database and a small GTFS fixture. Each test class runs in a fresh JVM. |
| `mvn -pl transitclockIntegration -am -P include-integration-tests test` | Integration tests: full AVL-trace replays. |
| `mvn install -P run-all-tests` | Everything. |
| `mvn verify -pl coverage-report -am` | Regenerates the aggregate coverage report at `coverage-report/target/site/jacoco-aggregate/`. |

There is no lint or formatting step. No coverage threshold is enforced.
Coverage is collected only for modules that inherit the root project
(`transitclock`, the two clients, the pipeline tests); the API, web UI and
integration modules do not inherit it and produce none.
*Source: `pom.xml`; `README.md`; `BUILD.md`; module `pom.xml` files.*

**[OPS-102]** (Extended) Each shaded JAR is the core module plus all its
dependencies with a manifest main class, built at the `package` phase. JAR
signature files (`META-INF/*.SF`, `*.DSA`, `*.RSA`) and `module-info.class`
are stripped from the merged archive; without that, Java 21 refuses to start
the archive with a signature-digest error.
*Source: `transitclock/pom.xml` `maven-shade-plugin` configuration.*

**[OPS-103]** (Extended) The web UI archive additionally contains a
JavaScript/CSS bundle built by Vite (a front-end build tool) from
`transitclockWebapp/frontend/`, placed in the archive under `/dist`. The
Maven build downloads a pinned Node.js (v22.12.0), runs `npm ci`, then
`npm run build`; at the test phase it runs `npm run test:ci` (Vitest), which
`-DskipTests` skips. See `13-web-ui-and-reports.md`.
*Source: `transitclockWebapp/pom.xml` `frontend-maven-plugin`,
`maven-war-plugin`; `transitclockWebapp/package.json`.*

### 3.21 Deployment topology

**[OPS-110]** (Core) A deployment of the Java system consists of these
processes and stores:

| Component | Count | Role | Listens on |
|---|---|---|---|
| PostgreSQL server | 1 | One *agency database* per agency (name defaults to the agency id) and one *web database* named `web`. MySQL is also supported; HSQLDB is used only by tests. | 5432 |
| Core JVM | 1 per agency | The engine. Holds all live state in memory; writes history to its agency database; serves the remote interfaces. | `transitclock.rmi.rmiPort` (integer, default 2099): RMI registry. `transitclock.rmi.secondaryRmiPort` (integer, default 2098): remote objects. |
| Tomcat 11 JVM | 1 (serves all agencies) | Hosts `api.war` (REST API and feeds at `/api`) and `web.war` (web UI at `/web`). Stateless apart from caches. | 8080 |

Connections:

- API → web database: API keys and the web agency registry.
- API and web UI → each Core: Java RMI to `<hostName of the web agency>:2099`
  then `:2098`. `hostName` comes from the web agency record, or from
  `transitclock.rmi.rmiHost` when that is set.
- Web UI reports → each agency database directly, using the connection
  details stored in the web agency record.
- Core → its agency database.
- Core → the vehicle-location feed (outbound HTTP or other, per AVL module).

*Source: `docs/setup.md` §8–§9; `docker-compose.yml`;
`configData/RmiConfig.java`; `db/webstructs/WebAgency.java`.*

**[OPS-111]** (Core) Multi-agency operation MUST be supported: several
agencies, each with its own database, its own active revisions and its own
engine state, served by one API endpoint in which the agency id is a URL path
segment (`/api/v1/key/<key>/agency/<agencyId>/…`), with the set of agencies
defined by the web agency registry rather than by the API's own
configuration. Adding an agency MUST NOT require restarting the engines of
other agencies.
*Source: `db/webstructs/WebAgency.java`; `docs/setup.md` §3, §7.*

In Java, two Cores on one host share the registry on
`transitclock.rmi.rmiPort` (IPC-301 and IPC-302 in
`10-service-interfaces.md`) and must be given different
`transitclock.rmi.secondaryRmiPort` values. Their log directories and PID
files differ without configuration, because both paths contain the agency ID
(RUN-161, RUN-051). The bundled `ehcache.xml` gives every Core the same
cache persistence directory, which one process locks, so each Core on a
shared file system also needs its own copy of that file with a different
directory.
The web agency record carries only a host name, so the API tier reaches every
Core through the single registry port configured in the API tier's own
`transitclock.rmi.rmiPort`; Cores given different registry ports cannot all
be reached by one API tier.

**[OPS-112]** (Extended) The remote-interface ports are for the deployment's
own processes. They MUST NOT be reachable from outside its private network, and
a reimplementation SHOULD authenticate callers. The shipped compose file exposes them only on the container network
and publishes the database and HTTP ports on the loopback interface only.
*Source: `docs/setup.md` §0 ("Custom HTTP headers on the AVL feed");
`docker-compose.yml` `ports`, `expose`.*

**[OPS-113]** (Extended) Container images (`docker/Dockerfile`, multi-stage):

| Stage / image | Base | Contents | Runs as | Default command |
|---|---|---|---|---|
| `builder` | `maven:3.9-eclipse-temurin-21` | Whole source tree at `/workspace`; result of `mvn -B -DskipTests install`, including the dependency cache in the image layers. | root | — |
| `tools` | `builder` | Adds the `psql` client. Used for one-off administration commands. | root | `bash` (no entry point) |
| `core-runtime` | `eclipse-temurin:21-jdk` | `/opt/transitclock/Core.jar`; directories `/var/log/transitclock`, `/var/run/transitclock`, `/usr/local/transitclock/cache` owned by the service user. Exposes 2099 and 2098. | UID 10001 | `java -jar /opt/transitclock/Core.jar` |
| `tomcat-runtime` | `tomcat:11.0-jdk21-temurin` | `api.war` and `web.war` in `/usr/local/tomcat/webapps/`; the default `ROOT` application removed. Exposes 8080. | UID 10002 | Tomcat's default (`catalina.sh run`) |

*Source: `docker/Dockerfile`.*

**[OPS-114]** (Extended) The compose file (`docker-compose.yml`) defines four
services. It is written for one agency: agency id `1`, agency database
`wmata`, Core host name `core`.

| Service | Image | Depends on | Published ports | Volumes | Health check |
|---|---|---|---|---|---|
| `db` | `postgres:17-alpine` | — | `127.0.0.1:5432` | named volume `postgres-data`; `docker/postgres-init.sh` as init script | `pg_isready -U postgres -d wmata` every 5 s, timeout 3 s, 10 retries |
| `tools` (compose profile `tools`; run with `docker compose run --rm tools …`) | `tools` stage | `db` healthy | — | `./.deploy` → `/deploy`; `./.deploy/conf` → `/etc/transitclock` read-only | — |
| `core` (host name `core`) | `core-runtime` stage | `db` healthy | none (2099, 2098 on the container network only) | `./.deploy/conf` → `/etc/transitclock` read-only; `./.deploy/logs` → `/var/log/transitclock` | TCP connect to `localhost:2099` every 5 s, timeout 3 s, 30 retries, 30 s start period |
| `tomcat` | `tomcat-runtime` stage | `db` healthy and `core` healthy | `127.0.0.1:8080` | `./.deploy/conf` → `/etc/transitclock` read-only | — |

`db`, `core` and `tomcat` restart unless stopped.
*Source: `docker-compose.yml`.*

**[OPS-115]** (Extended) Environment variables used by the container
deployment:

| Variable | Read by | Meaning |
|---|---|---|
| `TRANSITCLOCK_DB_PASSWORD` | `.env` → compose; `db` init script; `core`; `tomcat`; `tools`; `quickstart.sh` | Password of the database role `transitclock`. Required: compose refuses to start `db`, `core`, `tomcat` or `tools` without it. `.env.example` ships the value `changeme`. |
| `TRANSITCLOCK_APIKEY` | `.env` → compose; `tomcat` | The web UI's API key (`-Dtransitclock.apikey`). May be empty while setting up; the `tomcat` service prints an explanation and exits with status 64 when it is empty. |
| `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_DB` | `db` (official image) | Superuser `postgres` / `postgres`; initial database `wmata`. |
| `PGPASSWORD` | `tools` | Set to `TRANSITCLOCK_DB_PASSWORD` so that `psql` does not prompt. |
| `JAVA_OPTS` | `core` (command `exec java $JAVA_OPTS -jar /opt/transitclock/Core.jar`) | See below. |
| `CATALINA_OPTS` | `tomcat` | See below. |
| `TRANSITCLOCK_DB_HOST`, `TRANSITCLOCK_DB_USER` | nothing | Set on `tools`; see quirk. |

`JAVA_OPTS` for `core`: `-Xmx6g -server`,
`-Dtransitclock.core.agencyId=1`,
`-Dtransitclock.configFiles=/etc/transitclock/transitclockConfig.xml`,
`-Dtransitclock.hibernate.configFile=/etc/transitclock/postgres_hibernate.cfg.xml`,
`-Dtransitclock.db.dbType=postgresql`, `-Dtransitclock.db.dbHost=db`,
`-Dtransitclock.db.dbName=wmata`, `-Dtransitclock.db.dbUserName=transitclock`,
`-Dtransitclock.db.dbPassword=<TRANSITCLOCK_DB_PASSWORD>`,
`-Dtransitclock.logging.dir=/var/log/transitclock`,
`-Dtransitclock.core.pidDirectory=/var/run/transitclock`,
`-Djava.rmi.server.hostname=core`.

`CATALINA_OPTS` for `tomcat`: the same `configFiles`, `hibernate.configFile`,
`dbType`, `dbHost`, `dbUserName`, `dbPassword`, with
`-Dtransitclock.db.dbName=web` and
`-Dtransitclock.apikey=<TRANSITCLOCK_APIKEY>`.
*Source: `docker-compose.yml`; `.env.example`; `docker/postgres-init.sh`.*

> **Quirk.** `TRANSITCLOCK_DB_HOST` and `TRANSITCLOCK_DB_USER` are set on the
> `tools` service, and a comment suggests `TRANSITCLOCK_DB_NAME`, but no
> program reads any of them: every Java program takes its database settings
> from `-D` properties, which the runbooks spell out on each command line.

> **Quirk.** `-Djava.rmi.server.hostname=core` is required so that the Core
> advertises a name the API tier can resolve. `docs/setup.md`
> ("Troubleshooting") reports that if the Core container is recreated with a
> new address, every API call fails with "Connection refused to host: core"
> until Tomcat is restarted. That was not reproduced here, and the client
> code does look the stub up again after a failed call (IPC-309), so the
> cause is **Unverified**. A reimplementation MUST reconnect without a
> restart of the API tier.

**[OPS-116]** (Extended) The database init script (`docker/postgres-init.sh`),
run once by the database image when its data volume is first created, MUST
be idempotent and MUST leave: a login role `transitclock` whose password is
`TRANSITCLOCK_DB_PASSWORD` (created, or its password reset if it exists);
that role owning, with all privileges on, the database `wmata`; and a
database `web` owned by that role (created only if absent). Any failed
statement aborts the script with a non-zero status. The script fails
immediately with an explanatory message if `TRANSITCLOCK_DB_PASSWORD` is
unset or empty.
*Source: `docker/postgres-init.sh`.*

**[OPS-117]** (Extended) Per-deployment files live in a git-ignored
directory `.deploy/` and a git-ignored `.env`:

| Path | Content | Mounted at |
|---|---|---|
| `.env` | `TRANSITCLOCK_DB_PASSWORD`, `TRANSITCLOCK_APIKEY` | read by compose |
| `.deploy/conf/transitclockConfig.xml` | Core/API configuration file (copy of `docs/examples/transitclockConfig.xml`; root element `transitclock`) | `/etc/transitclock/` |
| `.deploy/conf/postgres_hibernate.cfg.xml` | Persistence configuration (copy of `docs/examples/postgres_hibernate.cfg.xml`): no URL, user or password — those come from the `-D` properties — connection pool 2–20, JDBC batch size 100, schema mode `update` | `/etc/transitclock/` |
| `.deploy/ddl/` | Output of `SchemaGenerator` | `/deploy/ddl` in `tools` |
| `.deploy/gtfs.zip` | The GTFS feed to import | `/deploy/gtfs.zip` in `tools` |
| `.deploy/logs/` | Core logs, `<agencyId>/core/<yyyy>/<MM>/<dd>/` (`*.log` for the current day, `*.log.gz` once rolled; RUN-161) | `/var/log/transitclock` in `core` |
| `.deploy/.state/` | Sentinel files of `quickstart.sh` | — |

On a Linux host `.deploy/logs` must be writable by UID 10001.
*Source: `docs/setup.md` §0; `docs/quickstart.md`; `quickstart.sh`;
`docs/examples/*`.*

**[OPS-118]** (Extended) The development override
(`docker-compose.dev.yml`, used as a second `-f` file) changes only the
`tomcat` service: it bind-mounts the web UI source directory
`transitclockWebapp/src/main/webapp` as the exploded application
`/usr/local/tomcat/webapps/web`, with the built `WEB-INF/lib`,
`WEB-INF/classes` and front-end bundle (`target/frontend-dist` → `dist`)
mounted read-only on top, and deletes the baked `web.war` at start so that
Tomcat does not redeploy over the mount. The API-key check and exit status 64
are unchanged. Page, style and script edits then appear on browser refresh;
compiled-code changes need a rebuild and a Tomcat restart.
*Source: `docker-compose.dev.yml`.*

**[OPS-119]** (Legacy) `transitclock/src/main/resources/tomcat/config/`
contains a Tomcat 7 `server.xml` and `catalina.properties` from the original
AWS-hosted service. Their only functional content: HTTP on port 8080 with
response compression on for `application/xml` and `application/json` bodies
of at least 512 bytes; AJP on 8009; a shared library directory
`${catalina.base}/shared/lib/*.jar`; and a long list of JARs excluded from
start-up scanning. They are not used by the Docker deployment. A
reimplementation SHOULD compress JSON and XML API responses on request
(`Accept-Encoding`), which is the one behavior worth keeping.
*Source: `transitclock/src/main/resources/tomcat/config/server.xml`,
`catalina.properties`, `README.txt`.*

### 3.22 `quickstart.sh`

**[OPS-120]** (Extended) `quickstart.sh` automates runbooks 1–5 below on the
compose deployment. Synopsis:

```
./quickstart.sh --gtfs-zip PATH --avl-url URL [--db-password PASS]
```

`-h`/`--help` prints usage and exits 0. An unknown flag, a missing
`--gtfs-zip` or a missing `--avl-url` prints usage and exits 1; a
non-existent GTFS file, a missing `docker` or Compose v2, an empty database
password, a database that does not become healthy within 120 s (60 polls,
2 s apart), or an API key that cannot be parsed, each prints a message and
exits 1. Any failing command aborts the script (`set -euo pipefail`).

Steps, in order. Steps marked *(once)* are skipped when their sentinel file
exists in `.deploy/.state/`:

1. Create `.env` from `.env.example` if absent. If `--db-password` is given,
   write it into `.env`; otherwise require a non-empty
   `TRANSITCLOCK_DB_PASSWORD` already in `.env`.
2. Create `.deploy/conf`, `.deploy/ddl`, `.deploy/logs`, `.deploy/.state`.
   Copy the two example configuration files into `.deploy/conf` unless
   already present. *(once: `config-patched`)* Rewrite `<agencyId>02</agencyId>`
   to `<agencyId>1</agencyId>` and set `<gtfsRealtimeFeedURI>` to the
   `--avl-url` value. Copy the GTFS zip to `.deploy/gtfs.zip` (always).
3. *(once: `images-built`)* `docker compose build`.
4. `docker compose up -d db` and wait for it to be healthy.
5. *(once: `schema-applied`)* Runbook 1.
6. *(once: `gtfs-imported`)* Runbook 2.
7. *(once: `web-agency-created`)* Runbook 3, web agency
   (`1 core wmata postgresql db transitclock <password>`).
8. *(once: `api-key-minted`, and only if `.env` has no key)* Runbook 3, API
   key (`-n ops -u http://localhost -e ops@example.org -p 555-0100
   -d 'Ops key'`); parse the key (OPS-075) and write it to `.env`.
9. `docker compose up -d core tomcat`.
10. Print the web UI URL (`http://localhost:8080/web/`), the API base URL and
    a smoke-test `curl` command.

*Source: `quickstart.sh`.*

> **Quirk.** `docs/quickstart.md` says the script "generates a random
> Postgres password if one isn't already set". It does not: it exits with an
> error. In practice `.env.example` supplies `changeme`, so a first run uses
> that. The AVL URL is substituted into the XML with `sed` using `|` as the
> delimiter and no XML escaping, so a URL containing `|` or `&` produces a
> broken configuration file. Because the GTFS zip is copied on every run but
> the import is guarded by a sentinel, re-running with a new zip does not
> re-import.

### 3.23 Operational lifecycle (runbooks)

Each runbook is a requirement on the reimplementation: there MUST be a
documented way to reach the stated invariant, runnable non-interactively and
exiting non-zero on failure. The commands shown are what the Java system uses
today; `<db props>` abbreviates
`-Dtransitclock.hibernate.configFile=<cfg> -Dtransitclock.db.dbType=postgresql
-Dtransitclock.db.dbHost=<host> -Dtransitclock.db.dbUserName=<user>
-Dtransitclock.db.dbPassword=<password>`.

**[OPS-130]** (Core) **Runbook 1 — provision the databases and create the
schema.**

Java today:

```
# as a database administrator
CREATE USER transitclock WITH PASSWORD '<password>';
CREATE DATABASE "<agency-db>" OWNER transitclock;
CREATE DATABASE web OWNER transitclock;

# from the transitclock module directory
mvn exec:java -Dexec.mainClass=org.transitclock.applications.SchemaGenerator \
    -Dexec.args="-o <ddl-dir> -p org.transitclock.db.structs"
mvn exec:java -Dexec.mainClass=org.transitclock.applications.SchemaGenerator \
    -Dexec.args="-o <ddl-dir> -p org.transitclock.db.webstructs"
psql -v ON_ERROR_STOP=1 -U transitclock -d <agency-db> \
    -f <ddl-dir>/ddl_postgres_org_transitclock_db_structs.sql
psql -v ON_ERROR_STOP=1 -U transitclock -d web \
    -f <ddl-dir>/ddl_postgres_org_transitclock_db_webstructs.sql
```

Invariant afterwards: the agency database contains every table and index of
the agency schema (for the tiers the implementation has built, DATA-009) and
no rows; the web database contains every table of the
web schema and no rows (both schemas: `01-domain-model-and-schema.md`); one
database role can read and write both. Applying the schema to a database
that already has it MUST fail visibly or be a no-op; it MUST NOT drop data.
*Source: `docs/setup.md` §3–§4; `quickstart.sh` step 5;
`docker/postgres-init.sh`.*

**[OPS-131]** (Core) **Runbook 2 — import GTFS and activate a revision.**

Java today:

```
java -Xmx2g -Dtransitclock.core.agencyId=<id> <db props> \
    -Dtransitclock.db.dbName=<agency-db> \
    -jar GtfsFileProcessor.jar -c <configFile> \
    -gtfsZipFileName <feed.zip> -storeNewRevs
```

Invariant afterwards: the agency database holds a complete new configuration
revision and an initial travel-times revision derived from the schedule, and
the single active-revisions record names that pair. Without `-storeNewRevs`
the data is stored but the active-revisions record is unchanged, and Core
keeps using the previous pair (which revision the data is stored under, and
when the Java import then fails, is in GTFS-076 and its Quirk). A failed import MUST NOT change the
active-revisions record. Details: `04-gtfs-import.md`.
*Source: `docs/setup.md` §6; `quickstart.sh` step 6.*

**[OPS-132]** (Core) **Runbook 3 — register the web agency and create an API
key.**

Java today:

```
java <db props> -jar CreateWebAgency.jar \
    <id> <core-host> <agency-db> postgresql <db-host> <db-user> <db-password>

java <db props> -Dtransitclock.db.dbName=web -jar CreateAPIKey.jar \
    -c <configFile> -n <name> -u <url> -e <email> -p <phone> -d <description>
```

The first command deliberately passes no `transitclock.db.dbName`, so the
record goes to the database named `web` (OPS-073); `<db props>` does not
include a database name. Adding `-Dtransitclock.db.dbName=<agency-db>` to it,
by analogy with runbook 2, would register the agency in the agency database.
The second command MUST name the web database, because `CreateAPIKey` has no
fallback (OPS-074).

Invariant afterwards: the web database has an active web agency record for
`<id>` whose host name resolves, from the API tier, to the host running that
agency's Core; and an API key record whose key has been printed. That key is
accepted in API URLs, and is the value given to the web UI as
`transitclock.apikey`. This runbook does not depend on runbook 2 and may run
before it.
*Source: `docs/setup.md` §7; `quickstart.sh` steps 7–8.*

**[OPS-133]** (Core) **Runbook 4 — run Core.**

Java today:

```
java -Xmx4g -server -Dtransitclock.core.agencyId=<id> \
    -Dtransitclock.configFiles=<configFile> <db props> \
    -Dtransitclock.db.dbName=<agency-db> \
    -Dtransitclock.logging.dir=<log-dir> \
    -Dtransitclock.core.pidDirectory=<pid-dir>/ \
    -jar Core.jar
```

Preconditions: runbooks 1 and 2. Invariant while running: the process has
loaded the active configuration revision (or the one named by `-configRev`);
every module listed in `transitclock.modules.optionalModulesList` is running;
the remote interfaces accept connections on the configured ports (the
deployment's health check is a TCP connect to the registry port); history is
being written to the agency database; logs are written under
`<log-dir>/<id>/core/<yyyy>/<MM>/<dd>/`. Core does not exit on its own.
Start-up details: `02-configuration-and-runtime.md`.
*Source: `docs/setup.md` §8; `docker-compose.yml` `core`;
`applications/Core.java` constructor.*

> **Quirk.** When the active-revisions record is not valid (either revision
> negative, which is the state of a freshly created schema before runbook 2),
> the Java Core does not stop: it logs `ActiveRevisions in database is not
> valid. The configuration revs must be set to proper values. …` at error
> level and continues start-up with the recorded revision. A code comment
> says this is deliberate, so that an AVL feed can be tested without GTFS
> data; see `02-configuration-and-runtime.md`, "Core startup". A
> reimplementation SHOULD refuse to start, with a clear message and a
> non-zero exit status, unless explicitly told to run without a schedule.

**[OPS-134]** (Core) **Runbook 5 — serve the API and feeds.**

Java today: copy `api.war` and `web.war` into Tomcat 11's `webapps/` and
start Tomcat with

```
CATALINA_OPTS="-Dtransitclock.configFiles=<configFile> <db props> \
    -Dtransitclock.db.dbName=web -Dtransitclock.apikey=<key>"
```

Preconditions: runbooks 3 and 4. Invariant: a request

```
GET http://<host>:8080/api/v1/key/<key>/agency/<id>/command/gtfs-rt/tripUpdates?format=human
```

returns status 200 with a text-format GTFS-realtime feed that is non-empty
once the Core has matched vehicles and generated predictions (typically
within one or two polls of the vehicle feed); without `format=human` the
same feed is returned in binary protocol-buffer form. The web UI is at
`http://<host>:8080/web/`. Without `transitclock.db.dbName=web` the API finds
no agencies; without `transitclock.apikey` the web UI refuses to render.
Details: `11-rest-api.md`, `12-realtime-feeds-and-commands.md`,
`13-web-ui-and-reports.md`.
*Source: `docs/setup.md` §9; `docker-compose.yml` `tomcat`;
`transitclockWebapp/src/main/webapp/template/includes.jsp`.*

**[OPS-135]** (Extended) **Runbook 6 — periodic travel-time update.**

Java today (not covered by `docs/setup.md`; scheduling is left to the
operator, for example a nightly cron job):

```
java -Dtransitclock.core.agencyId=<id> -Dtransitclock.configFiles=<configFile> \
    <db props> -Dtransitclock.db.dbName=<agency-db> \
    -jar UpdateTravelTimes.jar <MM-dd-yyyy start> [<MM-dd-yyyy end>]
```

The dates are read by the general date parser (`03-utilities.md`, "Parsing
dates and date-times"), which is lenient: a date in another layout, such as
`2016-06-20`, is not rejected but read as a different day (6 December 2187
for that example), the run then finds no history, stores nothing and exits
0. Exit statuses are in the table of OPS-080.

Invariant after a run that found history for the period: a new travel-times
revision, one greater than the previous active one, has been stored for the
active configuration revision and the active-revisions record names it. A
run that found no history changes nothing. A running Core reads the
active-revisions record only at start-up, so it MUST be restarted (runbook 4)
to use the new travel times. Details:
`09-travel-times-and-prediction-accuracy.md`.
*Source: `applications/UpdateTravelTimes.java` `main()`,
`manageSessionAndProcessTravelTimes()`; `applications/Core.java` constructor.*

**[OPS-136]** (Core) **Runbook 7 — update GTFS while running.**

Java today: repeat runbook 2 with the new feed while Core keeps running on
the old revision, then restart Core (`docker compose restart core`, or stop
and start the process). Old revisions remain in the database.

Invariant: until the restart, Core and the API continue to serve predictions
from the previous revision without interruption; after the restart Core uses
the new revision. The cost of the restart is that all in-memory state
(vehicle matches, predictions, learned caches) is rebuilt from the next
vehicle reports and from history, so there is a gap of at least one polling
cycle with no predictions. For the Java system `docs/setup.md` says the API
tier must also be restarted if the Core's network address changed (OPS-115
quirk).

The optional `GtfsUpdatedModule` only downloads a changed feed file and
e-mails the recipients of OPS-014; it does not import or activate anything
(see `04-gtfs-import.md`).
*Source: `docs/setup.md` §10; `docs/quickstart.md` "Updating GTFS later";
`gtfs/GtfsUpdatedModule.java`.*

> **Quirk.** `docs/setup.md` §9 refers to `/etc/default/tomcat9` and
> `/var/lib/tomcat9` although Tomcat 9 cannot run the archives, and §0 refers
> to a `tomcat.env` file that does not exist; the key is in `.env`.

### 3.24 Continuous integration

**[OPS-140]** (Extended) The CI job (`.github/workflows/ci.yml`) runs on
every push and pull request to `develop`, `main` or `master`, on Ubuntu with
Temurin JDK 21 and a cached Maven repository, as one job with these steps in
order; a failing step fails the job:

1. `mvn -B -ntp verify` — build and unit tests of the default modules.
2. `mvn -B -ntp -pl transitclockPipelineTests -am -P include-pipeline-tests test`
   — pipeline tests.
3. `mvn -B -ntp -pl transitclockIntegration -am -P include-integration-tests test`
   — integration tests.
4. Container smoke test: build the `tomcat-runtime` image; run it with
   `TRANSITCLOCK_APIKEY=ci-smoke` and port 8080 published, with no Core and
   no database; then
   - within 60 s the container log MUST show that both `api.war` and
     `web.war` finished deploying and MUST NOT contain
     `UnsupportedClassVersionError`;
   - within 30 s a request to
     `http://localhost:8080/api/v1/key/ci-smoke/agency/1/command/routes` MUST
     return some response body (any status), and neither that body nor the
     container log may contain `Unsupported class file major version`, and
     the body may not report that the API application failed to initialize.
5. Always: upload the aggregate coverage report as an artifact. On failure:
   upload the test reports.

*Source: `.github/workflows/ci.yml`.*

The smoke test exists because nothing else starts the servlet container: it
catches a runtime that is too old for the compiled classes, an archive built
for the wrong servlet API, and a REST framework that cannot scan the classes.

### 3.25 `tools/`

**[OPS-145]** (Extended) `tools/` contains one tool, `tools/wmata_capture/`,
used only to refresh test fixtures; it is not part of the product.

| File | Role |
|---|---|
| `capture.py` | Long-running Python script (run with `uv`; dependencies declared inline) that downloads WMATA's current GTFS feed and records live bus positions into one CSV per vehicle in the format the batch CSV AVL module reads. Needs `WMATA_API_KEY` from the environment or `tools/wmata_capture/.env`. |
| `subset_gtfs.py` | Cuts a GTFS feed down to one chosen route for a small fixture. |
| `find_detour_candidates.py` | Scans captured traces for vehicles that leave their route, as candidate detour test cases. |
| `.env.example`, `README.md` | Key template and instructions. |

Specified in `15-end-to-end-acceptance.md`.
*Source: `tools/wmata_capture/*`.*

## 4. Configuration

Parameters are registered configuration values (settable in the configuration
file or as a system property; see `02-configuration-and-runtime.md`) unless
the "Kind" column says *system property*, in which case no
parameter declares it and the value is read directly from the property store.
It too can be set on the command line or, like any property, in a
configuration file (RUN-009).

### 4.1 Monitoring

| Name | Type, default, unit | Kind | Effect |
|---|---|---|---|
| `transitclock.monitoring.secondsBetweenMonitorinPolling` | integer, default 120, seconds | parameter | Interval between monitoring cycles of the monitoring module, and the delay before the first one (OPS-004). The name is misspelled in the code. |
| `transitclock.monitoring.emailRecipients` | string, no default | parameter | Comma-separated recipient addresses for monitor notifications and for the GTFS-updated notification. When unset, no monitoring e-mail is sent at all (OPS-011). |
| `transitclock.monitoring.avlFeedEmailRecipients` | string, default `monitoring@transitclock.org` | parameter | Recipients for the AVL feed monitor's notifications (OPS-012). |
| `transitclock.monitoring.retryTimeoutSecs` | integer, default 5, seconds | parameter | Delay before a newly triggered monitor is re-checked; 0 disables the re-check (OPS-007). |
| `transitclock.monitoring.allowableNoAvlSecs` | integer, default 300, seconds | parameter | Maximum age of the last AVL report before the AVL feed monitor triggers (OPS-016). |
| `transitclock.monitoring.minPredictableBlocks` | double, default 0.50, fraction | parameter | Predictability monitor triggers below this fraction (OPS-019). |
| `transitclock.monitoring.minPredictableBlocksGap` | double, default 0.25, fraction | parameter | Added to the threshold while the predictability monitor is triggered. |
| `transitclock.monitoring.minimumPredictableVehicles` | integer, default 3, vehicles | parameter | Floor applied to the predictable-vehicle count before the fraction is computed. |
| `transitclock.monitoring.maxQueueFraction` | double, default 0.4, fraction | parameter | Database queue monitor triggers above this level (OPS-021). |
| `transitclock.monitoring.maxQueueFractionGap` | double, default 0.1, fraction | parameter | Subtracted from the threshold while the database queue monitor is triggered. |
| `transitclock.monitoring.cpuThreshold` | double, default 0.99, fraction | parameter | System CPU monitor triggers at or above this load (OPS-024). |
| `transitclock.monitoring.cpuThresholdGap` | double, default 0.1, fraction | parameter | Subtracted from the threshold while the CPU monitor is triggered. |
| `transitclock.monitoring.availableFreePhysicalMemoryThreshold` | integer (64-bit), default 10 485 760 (10 × 1024 × 1024), bytes | parameter | System memory monitor triggers below this free memory (OPS-023). |
| `transitclock.monitoring.availableFreePhysicalMemoryThresholdGap` | integer (64-bit), default 157 286 400 (150 × 1024 × 1024), bytes | parameter | Added to the threshold while the memory monitor is triggered. |
| `transitclock.monitoring.usableDiskSpaceThreshold` | integer (64-bit), default 1 073 741 824 (1024³), bytes | parameter | System disk space monitor triggers below this usable space on `/` (OPS-025). |
| `transitclock.monitoring.usableDiskSpaceThresholdGap` | integer (64-bit), default 104 857 600 (100 × 1024 × 1024), bytes | parameter | Added to the threshold while the disk monitor is triggered. |
| `transitclock.enableSystemMonitoring` | string compared to `true` ignoring case, default absent (off) | system property | Adds the four system monitors (OPS-002). |
| `transitclock.utils.emailConfigFile` | string, default `/usr/local/transitclock/config/emailconfig.properties` | parameter | Properties file with the SMTP settings (OPS-013). |
| `transitclock.environmentName` | string, default absent | system property | CloudWatch namespace; one of the four values that enable the metrics service (OPS-027). |
| `transitclock.cloudwatch.awsAccessKey` | string, default absent | system property | AWS access key for CloudWatch. |
| `transitclock.cloudwatch.awsSecretKey` | string, default absent | system property | AWS secret key for CloudWatch. |
| `transitclock.cloudwatch.awsEndpoint` | string, default absent | system property | CloudWatch endpoint URL. |
| `transitclock.core.pidDirectory` | string, default `/usr/local/transitclock/` | parameter | Directory prefix of the PID file (OPS-042). Must end with a path separator. |

### 4.2 Maintenance

All are parameters. "No default" means the module fails with a null value
when the parameter is unset.

| Name | Type, default, unit | Effect |
|---|---|---|
| `transitclock.maintenance.timeToArchive` | string, default `01:00:00`, `HH:MM:SS` in the agency time zone | Time of day of the daily archive pass (OPS-050). |
| `transitclock.maintenance.awsRegion` | string, default `us-west-2` | AWS region of the Glacier vaults. |
| `transitclock.maintenance.logDirForInventoryFile` | string, no default | Directory of the vault log files (OPS-057). |
| `transitclock.maintenance.logFileBaseDir` | string, no default | Base directory; archive entry names are relative to it (OPS-054). |
| `transitclock.maintenance.logFileSubDir` | string, no default | Sub-directory of the base directory to walk for the first archive, typically `<agencyId>/core`. |
| `transitclock.maintenance.awsVaultName` | string, no default | Vault for the first archive. |
| `transitclock.maintenance.daysTillFilesArchived` | integer, default 90, days | Age at which a file makes its directory eligible for the first archive. |
| `transitclock.maintenance.logFileSubDir2` | string, default none | Sub-directory for the optional second archive. |
| `transitclock.maintenance.awsVaultName2` | string, default none | Vault for the second archive; setting it enables the second archive (OPS-051). |
| `transitclock.maintenance.daysTillFilesArchived2` | integer, default 90, days | Age threshold for the second archive. |

AWS credentials for Glacier are not parameters: they come from the AWS
default credential chain (OPS-056).

### 4.3 Command-line programs

| Name | Type, default | Used by | Effect |
|---|---|---|---|
| `transitclock.core.timezone` | string, no default | `AvlReportsFromDbToCsv` only | Process default time zone, by name. Unset leaves the host's zone. |
| `transitclock.avl.gtfsRealtimeFeedURIs` | string list separated by `;`, no default | `ConvertGtfsRtToCsvFile` | Input feeds (OPS-077). |
| `transitclock.avl.csvFileOutputDir` | string, default `/Users/Mike/gtfsRealtimeData/csv` | `ConvertGtfsRtToCsvFile` | Output directory. |
| `transitclock.avl.timeZoneStr` | string, default empty | `ConvertGtfsRtToCsvFile` | Time zone for the time columns. |
| `transitclock.avl.offsetForMapOfChina` | boolean, default false | `ConvertGtfsRtToCsvFile` | Apply the China map offset to coordinates. |
| `transitclock.db.dbName` | string, default unset | all database programs | Database name. When unset, a program working for an agency uses the agency id, `CreateWebAgency` uses `web`, and `CreateAPIKey` and the API tier fail. MUST be the web database's name (`web`) for `CreateAPIKey` and for the API tier; for `CreateWebAgency` MUST be either unset or the web database's name (OPS-073). Has no effect when the database configuration file supplies a connection URL. Owned by `02-configuration-and-runtime.md`. |
| `transitclock.rmi.rmiHost` | string, default none | `RmiQuery`, API tier | Overrides the Core host name from the web agency registry. Owned by `10-service-interfaces.md`. |
| `transitclock.apikey` | string, default absent; system property | web UI | The API key the web UI uses for its own calls. Owned by `13-web-ui-and-reports.md`. |
| `transitclock.logging.dir` | string, default `/Logs`; system property read by the logging configuration | all programs | Root of the log directory tree. Owned by `02-configuration-and-runtime.md`. |

The parameters of the agency-specific classes are named in the table of
OPS-090 and are not repeated here.

## 5. Porting notes

> **Porting note (one binary, subcommands).** Ship one statically linked
> executable, here called `transitclock`, with subcommands. That removes the
> JAR-per-program packaging, the shaded-JAR class-loading problem, and the
> need for a build-tool image to run administration commands. A suggested
> mapping:
>
> | Java program | Go subcommand |
> |---|---|
> | `Core` | `transitclock core` (one agency per process), or `transitclock serve` running the API and one or more agency engines in one process |
> | Tomcat + `api.war` | `transitclock api` (or part of `serve`) |
> | Tomcat + `web.war` | `transitclock web`, or static assets embedded in the API server (see `13-web-ui-and-reports.md`) |
> | `SchemaGenerator` + `psql -f` | `transitclock schema print --db agency\|web` and `transitclock schema apply --db agency\|web` |
> | `GtfsFileProcessor` | `transitclock gtfs import [--activate]` |
> | `CreateWebAgency` | `transitclock agency add` (plus `list`, `update`, `remove`, which Java lacks) |
> | `CreateAPIKey` | `transitclock apikey create` (plus `list`, `revoke`) |
> | `UpdateTravelTimes` | `transitclock traveltimes update` |
> | `ScheduleGenerator` | `transitclock schedule generate` |
> | `RmiQuery` | `transitclock query` |
> | `DbTest` | `transitclock db check` |
> | `AvlReportsFromDbToCsv` | `transitclock avl export` |
> | `ConvertGtfsRtToCsvFile` | `transitclock avl convert-gtfsrt` |
> | (none) | `transitclock db prune --older-than <days>` (OPS-060) |
>
> Every subcommand should exit 0 on success and non-zero on failure, write
> diagnostics to standard error, and write only its result to standard
> output. The Java programs' exit-status quirks (OPS-072, OPS-073, OPS-074)
> should not be copied.

> **Porting note (schema).** Go has no annotation-derived DDL. Embed
> versioned SQL migration files in the binary (`embed.FS`), one set for the
> agency schema and one for the web schema, generated once from
> `01-domain-model-and-schema.md` and then maintained by hand. `schema print`
> satisfies OPS-070 (reviewable SQL); `schema apply` records the applied
> version in the database so that a second run is a no-op. Do not create or
> alter tables implicitly at start-up, which the Java example configuration
> does (`hbm2ddl.auto=update`). PostgreSQL is the only dialect the Go port
> needs; Oracle and MySQL output is Legacy.

> **Porting note (replacing RMI).** Java RMI has no Go equivalent and is the
> source of the stale-stub restart problem (OPS-115 quirk). Two workable
> shapes, both of which keep OPS-111 (multi-agency behind one API):
>
> 1. *Single process.* One `serve` process hosts the HTTP API and an engine
>    per agency as in-process components; the service interfaces of
>    `10-service-interfaces.md` become Go interfaces called directly. The
>    agency registry still lives in the web database so that agencies can be
>    listed, and an engine can be started or stopped without restarting the
>    others. Simplest to operate; one failure domain; memory of all agencies
>    in one heap.
> 2. *Process per agency.* `core` processes each expose the service
>    interfaces over an authenticated RPC (gRPC or HTTP/JSON) on one port;
>    the `api` process routes by agency id using the web agency registry,
>    which then needs a port (or full address) column in addition to the
>    host name. Connections must be re-established automatically.
>
> The spec's acceptance tests are written against the HTTP API and the
> databases, so either shape can pass them. Whichever is chosen, the internal
> port must stay private (OPS-112) or be authenticated.

> **Porting note (replacing Tomcat).** Use `net/http`. Serve the API under
> `/api/v1/…` exactly as specified in `11-rest-api.md` so that existing
> clients and the smoke test of OPS-134 work unchanged; serve the web UI
> under `/web/`. Apply gzip to JSON and XML responses on request (OPS-119).
> The web UI's API key becomes ordinary configuration (an environment
> variable is enough); keep the behavior that the UI refuses to start
> without it, with a clear message, rather than rendering pages whose calls
> all fail.

> **Porting note (configuration of deployments).** The Java deployment
> passes about a dozen `-D` properties on every command line. In Go, accept
> the same parameter names from the configuration file and add environment
> variables for the deployment-specific ones (database URL or host, user,
> password, agency id, log directory, API key), so that a compose file needs
> no command-line assembly. The unused `TRANSITCLOCK_DB_HOST` and
> `TRANSITCLOCK_DB_USER` variables of OPS-115 are the natural names.

> **Porting note (containers).** One small image (distroless or scratch)
> containing the one binary replaces the `tools`, `core-runtime` and
> `tomcat-runtime` images; the service differs only by subcommand. Keep the
> non-root user, the read-only configuration mount, the health check
> (prefer an HTTP health endpoint over a bare TCP connect) and the
> loopback-only published ports. Keep `docker/postgres-init.sh` as is.

> **Porting note (monitoring).** Implement the monitors as values of one
> interface (`Type()`, `Check(ctx) Result`) driven by a single goroutine per
> agency on a ticker; keep `wasTriggered` per monitor in that goroutine so no
> locking is needed, and publish the latest results through an atomic
> snapshot that the status endpoint reads (this implements the SHOULD of
> OPS-005). Send e-mail with `net/smtp` from a goroutine so a slow mail
> server cannot stall a cycle, and take SMTP settings from ordinary
> configuration rather than a Java-properties file. Read free memory from
> `/proc/meminfo`, CPU load from two samples of `/proc/stat`, and disk space
> with `syscall.Statfs`; on platforms without these, the system monitors
> report "not triggered" with no message, as the Java code does when a
> reading is unavailable.

> **Porting note (metrics).** Replace the CloudWatch publisher with a
> metrics interface whose default implementation is a no-op (OPS-029), plus
> a Prometheus `/metrics` endpoint or an optional CloudWatch implementation.
> Keep the metric names of OPS-030 only if existing dashboards depend on
> them; otherwise fix the naming quirks.

> **Porting note (archiving).** Glacier vault uploads are an obsolete
> pattern; object storage with a lifecycle rule (S3 with a transition to a
> cold storage class) gives the same result with no vault log and no
> inventory job. A port MAY implement OPS-050 to OPS-057 against S3, keeping
> the rules that matter: daily schedule, age threshold, one archive per day
> directory named by its date, and delete only after a confirmed upload. A
> port MAY also leave log shipping and retention to the platform (container
> log drivers, logrotate) and omit the module, since it is Extended.

> **Porting note (CI).** Mirror OPS-140: `go vet` and `go test ./...` for
> unit tests; a second job for tests that need PostgreSQL (the Java pipeline
> tests use an in-memory database, which Go lacks, so use a service
> container); a third for the end-to-end replays of
> `15-end-to-end-acceptance.md`; and a container smoke test that builds the
> image, starts the API with no engine and no database, and checks that it
> answers HTTP. Add `gofmt`/`golangci-lint`, which the Java build has no
> equivalent of.

> **Porting note (exit statuses).** Java's `System.exit(-1)` is seen by a
> shell as 255 and an uncaught exception as 1. Scripts in this repository
> test only for zero or non-zero. A port should use 0 for success, 2 for
> usage errors and 1 for other failures, and keep 64 for "required
> deployment setting missing" if the compose command of OPS-115 is kept.

## 6. Acceptance tests

Unless a test says otherwise, monitoring tests assume the default parameter
values of section 4.1, agency id `1`,
`transitclock.monitoring.emailRecipients` = `ops@example.org`, and a monitor
whose `wasTriggered` is false. "Evaluate" means the procedure of OPS-007.
Tests of monitors need three test doubles: a clock, a recorder in place of
the SMTP sender, and a recorder in place of the database write queue.

### 6.1 Monitoring: existing tests

#### AT-OPS-001 — CPU monitor tolerates an unreadable second reading
- Covers: OPS-024
- Source: existing test
  `transitclock/src/test/java/org/transitclock/monitoring/SystemCpuMonitorTest.java`
  `triggered_doesNotNpeWhenSecondReadingIsNull`
- Given: the local time of day is at least 12 minutes after midnight (the
  Java test returns without asserting when it is not); the CPU load source
  returns 1.0 on the first read and "unavailable" on the second; sleeping is
  stubbed to return at once; a System CPU monitor for agency `test-agency`
  with no e-mail sender.
- When: the monitor's primary check runs.
- Then: it returns not triggered and raises no error.

#### AT-OPS-002 — Free physical memory is readable
- Covers: OPS-023
- Source: existing test
  `transitclock/src/test/java/org/transitclock/monitoring/SystemMemoryMonitorTest.java`
  `getFreePhysicalMemoryBytes_returnsValueOnHotspot`
- Given: a supported runtime platform.
- When: the free-physical-memory reader is called.
- Then: it returns a value (not "unavailable"), and the value is ≥ 0.

#### AT-OPS-003 — System CPU load is readable
- Covers: OPS-024
- Source: existing test
  `transitclock/src/test/java/org/transitclock/monitoring/SystemMemoryMonitorTest.java`
  `getSystemCpuLoad_returnsValueOnHotspot`
- Given: a supported runtime platform.
- When: the CPU load reader is called.
- Then: it returns a value (not "unavailable") in the range −1.0 to 1.0
  inclusive. (A negative value means no sample is available yet.)

#### AT-OPS-004 — Monitoring event message truncation and value coercion
- Covers: OPS-010
- Source: existing test
  `transitclock/src/test/java/org/transitclock/db/structs/MonitoringEventTest.java`
  `shortMessageIsStoredAsIs`, `longMessageIsTruncatedToMaxLength`,
  `messageOfExactlyMaxLengthIsUntouched`, `nanValueIsCoercedToZero`,
  `regularValueIsStoredAsIs`
- Given: a monitoring event built with time = epoch millisecond 1, type
  `CPU`, triggered = true, and the message and value below.

| Message | Value | Stored message | Stored value |
|---|---|---|---|
| `short` | 1.5 | `short` | 1.5 |
| `a` repeated 600 times | 1.5 | `a` repeated 512 times | 1.5 |
| `b` repeated 512 times | 1.5 | `b` repeated 512 times (unchanged) | 1.5 |
| `msg` | NaN | `msg` | 0.0 |
| `msg` | 42.5 | `msg` | 42.5 |

### 6.2 Monitoring: derived scenarios

#### AT-OPS-010 — Monitor set without system monitoring
- Covers: OPS-002, OPS-003, OPS-040
- Source: derived from OPS-002.
- Given: a Core started without `transitclock.enableSystemMonitoring`.
- When: the server-status `get` operation is called.
- Then: the result has exactly four entries whose types are, in order,
  `AVL feed`, `Predictability`, `Database Queue`, `Active Blocks`.

#### AT-OPS-011 — Monitor set with system monitoring
- Covers: OPS-002, OPS-003, OPS-040
- Source: derived from OPS-002.
- Given: a Core started with `transitclock.enableSystemMonitoring` = `TRUE`
  (upper case, to show the comparison ignores case).
- When: the server-status `get` operation is called.
- Then: the result has exactly eight entries whose types are, in order,
  `AVL feed`, `Predictability`, `Database Queue`, `Active Blocks`,
  `System Memory`, `System CPU`, `System Disk Space`, `Database`.

#### AT-OPS-012 — New problem that persists through the retry sends one ERROR e-mail
- Covers: OPS-007, OPS-008, OPS-010, OPS-011, OPS-021
- Source: derived from OPS-007 steps 5–6 and OPS-021. 0.45 > 0.40, so the
  check is triggered both times.
- Given: a Database Queue monitor; the write queue reports level 0.45 and
  size 225000 on every read.
- When: the monitor is evaluated once.
- Then:
  - the primary check ran twice, with a 5-second sleep between;
  - one monitoring event was queued: type `Database Queue`, triggered = true,
    value 0.45, message
    `Database queue fraction=0.45 while max allowed fraction=0.40, and items in queue=225000.`;
  - one e-mail was sent to `ops@example.org` with subject
    `ERROR - Database Queue - 1` and the same text as body;
  - the evaluation returned true and `wasTriggered` is now true.

#### AT-OPS-013 — A problem that clears during the retry is suppressed
- Covers: OPS-007
- Source: derived from OPS-007 step 6.1. Second reading 0.35 is not > 0.40
  (the un-shifted threshold applies because `wasTriggered` is still false).
- Given: a Database Queue monitor; the write queue reports level 0.45 on the
  first read and 0.35 on the second.
- When: the monitor is evaluated once.
- Then: no e-mail was sent; the evaluation returned false; `wasTriggered` is
  false; exactly one monitoring event was queued, with triggered = true and
  value 0.45 (the quirk "suppressed blip still leaves a record").

#### AT-OPS-014 — A monitor that stays triggered does not notify again
- Covers: OPS-007, OPS-008
- Source: derived from OPS-007. With `wasTriggered` true the threshold is
  0.4 − 0.1 = 0.30000000000000004 in binary floating point; 0.45 exceeds it.
- Given: the monitor of AT-OPS-012 after that test (`wasTriggered` true); the
  write queue still reports level 0.45.
- When: the monitor is evaluated three more times.
- Then: no further e-mail was sent; there was no retry sleep; each evaluation
  returned true and queued one monitoring event with triggered = true.

#### AT-OPS-015 — Hysteresis, then an OK e-mail when the problem clears
- Covers: OPS-007, OPS-008, OPS-011, OPS-021
- Source: derived from OPS-021 step 6. Threshold while triggered is
  0.30000000000000004: 0.35 is above it, 0.25 is not.
- Given: a Database Queue monitor with `wasTriggered` true.
- When: it is evaluated with level 0.35 (size 175000), then with level 0.25
  (size 125000), then again with level 0.25.
- Then:
  - first evaluation: returns true; no e-mail; one event, triggered = true;
  - second evaluation: returns false; one e-mail to `ops@example.org` with
    subject `OK - Database Queue - 1` and body
    `Database queue fraction=0.25 while max allowed fraction=0.40, and items in queue=125000.`;
    one event with triggered = false and value 0.25; `wasTriggered` is now
    false;
  - third evaluation: returns false; no e-mail; no event.

#### AT-OPS-016 — The same level does not trigger from the cleared state
- Covers: OPS-021
- Source: derived from OPS-021 step 6: 0.35 is not > 0.40.
- Given: a Database Queue monitor with `wasTriggered` false; level 0.35.
- When: it is evaluated.
- Then: returns false; no e-mail; no event; no retry sleep.

#### AT-OPS-017 — No recipients configured
- Covers: OPS-011
- Source: derived from OPS-011.
- Given: as AT-OPS-012 but `transitclock.monitoring.emailRecipients` unset.
- When: the monitor is evaluated twice.
- Then: no e-mail was attempted in either evaluation; an error was logged in
  the first; `wasTriggered` is true after the first; the second evaluation
  performed no retry sleep; each queued one event with triggered = true.

#### AT-OPS-018 — Retry disabled
- Covers: OPS-007
- Source: derived from OPS-007 step 6.1.
- Given: as AT-OPS-012 but `transitclock.monitoring.retryTimeoutSecs` = 0.
- When: the monitor is evaluated once.
- Then: the primary check ran exactly once; there was no sleep; the ERROR
  e-mail of AT-OPS-012 was sent.

#### AT-OPS-019 — AVL feed outage with no active blocks is acceptable
- Covers: OPS-007, OPS-009, OPS-016, OPS-017
- Source: derived from OPS-016 and OPS-017. Age 400 000 ms > 300 × 1000 ms;
  400000 / 1000 = 400.
- Given: an AVL feed monitor; the last AVL report's GPS time is 400 000 ms
  before the clock; there are no currently active blocks.
- When: the monitor is evaluated once.
- Then:
  - no e-mail was sent and there was no retry sleep;
  - the evaluation returned true; `wasTriggered` is still false;
  - one event was queued with triggered = true, value 400 and message
    `Last valid AVL report was 400 secs old while allowable age is 300 secs as specified by parameter transitclock.monitoring.allowableNoAvlSecs . No currently active blocks so AVL feed considered to be OK.`;
  - the stats are, in order: `Last report` = `400 sec ago`;
    `Allowable age` = `300 sec`; `Note` = `No active blocks - AVL gap is OK`.

#### AT-OPS-020 — AVL feed outage with active blocks notifies the AVL recipients
- Covers: OPS-011, OPS-012, OPS-016
- Source: derived from OPS-012 and OPS-016.
- Given: an AVL feed monitor; `transitclock.monitoring.avlFeedEmailRecipients`
  = `avl@example.org`; the last AVL report is 400 000 ms old at both the
  first check and the re-check (the test clock does not advance during the
  sleep); at least one block is currently active.
- When: the monitor is evaluated once.
- Then: one e-mail was sent to `avl@example.org` (not to `ops@example.org`)
  with subject `ERROR - AVL feed - 1` and body
  `Last valid AVL report was 400 secs old while allowable age is 300 secs as specified by parameter transitclock.monitoring.allowableNoAvlSecs .`

#### AT-OPS-021 — AVL feed age boundary
- Covers: OPS-016
- Source: derived from OPS-016 steps 2 and 5 (`ageSecs` = age ÷ 1000,
  integer division; triggered when age > 300 000 ms).

| Age of last report (ms) | `ageSecs` | Triggered |
|---|---|---|
| 299 999 | 299 | no |
| 300 000 | 300 | no |
| 300 001 | 300 | yes |
| 400 000 | 400 | yes |

#### AT-OPS-022 — Predictability fraction, threshold and hysteresis
- Covers: OPS-019
- Source: derived from OPS-019. `adjusted` = max(vehicles, 3); `fraction` =
  `adjusted` ÷ blocks; threshold 0.50, or 0.50 + 0.25 = 0.75 when
  `wasTriggered`; triggered when `fraction` < threshold.
- Given: the stated number of currently active blocks, and the stated number
  of vehicles each assigned to a different one of those blocks.

| Active blocks | Vehicles | `wasTriggered` | `adjusted` | `fraction` | `twoDigit(fraction)` | Threshold | Triggered |
|---|---|---|---|---|---|---|---|
| 10 | 4 | false | 4 | 4 ÷ 10 = 0.4 | `0.40` | 0.50 | yes |
| 10 | 5 | false | 5 | 5 ÷ 10 = 0.5 | `0.50` | 0.50 | no |
| 10 | 7 | true | 7 | 7 ÷ 10 = 0.7 | `0.70` | 0.75 | yes |
| 10 | 8 | true | 8 | 8 ÷ 10 = 0.8 | `0.80` | 0.75 | no |
| 2 | 0 | false | 3 | 3 ÷ 2 = 1.5 | `1.50` | 0.50 | no |
| 6 | 0 | false | 3 | 3 ÷ 6 = 0.5 | `0.50` | 0.50 | no |
| 7 | 0 | false | 3 | 3 ÷ 7 = 0.428571… | `0.43` | 0.50 | yes |

#### AT-OPS-023 — Predictability message and stats when triggered
- Covers: OPS-019
- Source: derived from OPS-019 steps 5–6 with the first row of AT-OPS-022.
- Given: three currently active blocks would be too few to trigger, so: ten
  active blocks with ids `B1` … `B10`, all with service id `WK`, enumerated
  in that order; one vehicle assigned to each of `B1`, `B2`, `B3`, `B4`.
- When: the primary check runs.
- Then: triggered; value 0.4; the message is (one line, ending with a space)
  `Predictable blocks fraction=0.40, minimum allowed fraction=0.50, active blocks=10, predictable vehicles=4 (minimumPredictableVehicles=4). Currently active blocks without vehicles: block=B5, serviceId=WK; block=B6, serviceId=WK; block=B7, serviceId=WK; block=B8, serviceId=WK; block=B9, serviceId=WK; block=B10, serviceId=WK; `
  and the stats are, in order: `Predictable` = `40.00%`; `Minimum allowed` =
  `50.00%`; `Active blocks` = `10`; `Predictable vehicles` = `4 (min 3)`.

#### AT-OPS-024 — Predictability message when not triggered
- Covers: OPS-019
- Source: derived from OPS-019 with the fifth row of AT-OPS-022.
- Given: two active blocks and no vehicles.
- When: the primary check runs.
- Then: not triggered; value 1.5; message
  `Predictable blocks fraction=1.50, minimum allowed fraction=0.50, active blocks=2, predictable vehicles=0 (minimumPredictableVehicles=3).`
  (no list of blocks); stats `Predictable` = `150.00%`, `Minimum allowed` =
  `50.00%`, `Active blocks` = `2`, `Predictable vehicles` = `0 (min 3)`.

#### AT-OPS-025 — Predictability with no active blocks
- Covers: OPS-019
- Source: derived from OPS-019 steps 2 and 7 and OPS-007 steps 5 and 7.
  `fraction` is 1.0; 1.0 < 0.50 is false and 1.0 < 0.75 is false.
- Given: no currently active blocks; the default thresholds; `wasTriggered`
  is false.
- When: the monitor is evaluated.
- Then: returns false; no event, no e-mail; message
  `No currently active blocks so predictability considered to be OK.`; stats
  `Active blocks` = `0`, `Note` = `No active blocks - predictability OK`.
- And given: the same, but `wasTriggered` is true (threshold 0.75); then:
  returns false; one event is queued with triggered = false, value 0.0 (the
  check set no value) and that message; one e-mail is sent to
  `ops@example.org` with subject `OK - Predictability - 1` and that message
  as body; `wasTriggered` is now false.
- And given: `transitclock.monitoring.minPredictableBlocks` = 1.5 and
  `wasTriggered` false; then: the primary check reports triggered
  (1.0 < 1.5), with the same message and stats.

#### AT-OPS-026 — System memory monitor
- Covers: OPS-023
- Source: derived from OPS-023 and the `memory` helper. Threshold
  10 485 760, or 10 485 760 + 157 286 400 = 167 772 160 when `wasTriggered`.
  `memory(5242880)`: 5242880 ≥ 10000 → 5242880 ÷ 1024 = 5120 KB; 5120 < 10000
  → `5,120KB`. `memory(10485760)`: → 10240 KB ≥ 10000 → 10 MB → `10MB`.
  `memory(104857600)`: → 102400 KB → 100 MB → `100MB`.
  `memory(209715200)`: → 204800 KB → 200 MB → `200MB`.

| Free bytes | `wasTriggered` | Triggered | Message |
|---|---|---|---|
| 5 242 880 | false | yes | `Free physical memory is 5,120KB while the limit is 10MB.` |
| 104 857 600 | false | no | `Free physical memory is 100MB while the limit is 10MB.` |
| 104 857 600 | true | yes (104 857 600 < 167 772 160) | `Free physical memory is 100MB while the limit is 10MB.` |
| 209 715 200 | true | no | `Free physical memory is 200MB while the limit is 10MB.` |
| unavailable | either | no | unchanged from the previous check |

#### AT-OPS-027 — System CPU monitor
- Covers: OPS-024
- Source: derived from OPS-024. Threshold 0.99, or 0.99 − 0.1 = 0.89 when
  `wasTriggered`. A second reading is taken only when the first is ≥ 0.99;
  the load is then the mean of the two.
- Given: local time 12:00:00.

| First reading | Second reading | `wasTriggered` | Load used | Triggered | Message |
|---|---|---|---|---|---|
| 1.0 | 1.0 | false | (1.0 + 1.0) ÷ 2 = 1.0 | yes | `CPU load is 1.00 while limit is 0.99.` |
| 1.0 | 0.5 | false | (1.0 + 0.5) ÷ 2 = 0.75 | no | `CPU load is 0.75 while limit is 0.99.` |
| 0.5 | not taken | false | 0.5 | no | `CPU load is 0.50 while limit is 0.99.` |
| 0.95 | not taken | true | 0.95 | yes (0.95 ≥ 0.89) | `CPU load is 0.95 while limit is 0.99.` |
| 0.5 | not taken | true | 0.5 | no | `CPU load is 0.50 while limit is 0.99.` |
| −1.0 | not taken | false | −1.0 | no | `CPU load is -1.00 while limit is 0.99.` |

- And: for the first row the stats are `CPU load` = `100.00%`, `Limit` =
  `99.00%`; for the last row `CPU load` = `N/A`, `Limit` = `99.00%`.

#### AT-OPS-028 — System CPU monitor is quiet just after midnight
- Covers: OPS-024
- Source: derived from OPS-024 step 1 (12 minutes = 720 seconds).

| Local time of day | CPU readings | Triggered | CPU load read? |
|---|---|---|---|
| 00:00:00 | 1.0, 1.0 | no | no |
| 00:11:59 | 1.0, 1.0 | no | no |
| 00:12:00 | 1.0, 1.0 | yes | yes |

#### AT-OPS-029 — System disk space monitor
- Covers: OPS-025
- Source: derived from OPS-025 and the `memory` helper. Threshold
  1 073 741 824, or 1 073 741 824 + 104 857 600 = 1 178 599 424 when
  `wasTriggered`. `memory(536870912)`: → 524288 KB → 512 MB → `512MB`.
  `memory(1073741824)`: → 1048576 KB → 1024 MB; 1024 < 10000 → `1,024MB`.
  `memory(1100000000)`: 1100000000 ÷ 1024 = 1074218 KB (integer division);
  1074218 ÷ 1024 = 1049 MB → `1,049MB`.
  `memory(2147483648)`: → 2097152 KB → 2048 MB → `2,048MB`.

| Usable bytes on `/` | `wasTriggered` | Triggered | Message |
|---|---|---|---|
| 536 870 912 | false | yes | `Usable disk space is 512MB while the minimum limit is 1,024MB.` |
| 1 100 000 000 | false | no | `Usable disk space is 1,049MB while the minimum limit is 1,024MB.` |
| 1 100 000 000 | true | yes (1 100 000 000 < 1 178 599 424) | `Usable disk space is 1,049MB while the minimum limit is 1,024MB.` |
| 2 147 483 648 | true | no | `Usable disk space is 2,048MB while the minimum limit is 1,024MB.` |

#### AT-OPS-030 — Database monitor outcomes
- Covers: OPS-026
- Source: derived from OPS-026.

| Condition | Triggered | Message | Stats |
|---|---|---|---|
| Delete, insert and read all succeed; the read returns the row | no | `Successfully read and wrote to database.` | `Status` = `OK` |
| The insert reports failure | yes | `Could not write DbTest object to database.` | `Status` = `Write failed` |
| The read returns no rows | yes | `Could not read DbTest objects from database.` | `Status` = `Read failed` |
| A step raises a database error with message `connection refused` | yes | `Problem accessing database. connection refused` | `Status` = `Error`; `Detail` = `connection refused` |

- And: after the first case the test table contains exactly one row, with
  id 999.

#### AT-OPS-031 — Formatting helpers
- Covers: OPS-016 to OPS-025 (message text)
- Source: derived from the definitions in section 2
  (`utils/StringUtils.java` `twoDigitFormat()`, `percentFormat()`,
  `memoryFormat()`).

| Function | Input | Output | Working |
|---|---|---|---|
| `twoDigit` | 0.4 | `0.40` | |
| `twoDigit` | 1.5 | `1.50` | |
| `twoDigit` | 0 | `0.00` | |
| `percent` | 0.5 | `50.00%` | 0.5 × 100 = 50 |
| `percent` | 1.5 | `150.00%` | 1.5 × 100 = 150 |
| `memory` | 0 | `0 bytes` | below 10 000 |
| `memory` | 9999 | `9,999 bytes` | below 10 000 |
| `memory` | 10000 | `9KB` | 10000 ÷ 1024 = 9 (integer division) |
| `memory` | 10485760 | `10MB` | 10240 KB → 10 MB |
| `memory` | 1073741824 | `1,024MB` | 1048576 KB → 1024 MB; 1024 < 10000 |
| `memory` | 10737418240 | `10GB` | 10485760 KB → 10240 MB → 10 GB |

#### AT-OPS-032 — "Check all" result
- Covers: OPS-006
- Source: derived from OPS-006.
- Given: an agency monitor without system monitoring in which the AVL feed
  monitor's evaluation returns true with full message `M1`, the Database
  Queue monitor's evaluation returns true with full message `M3`, and the
  other two return false.
- When: "check all" runs.
- Then: it returns the string ` M1 M3` (each message preceded by one space).
- And given: all four evaluations return false; then: it returns no value
  (null), not an empty string.

#### AT-OPS-033 — Monitoring module cadence
- Covers: OPS-004
- Source: derived from OPS-004 with the default interval of 120 s.
- Given: the monitoring module started at time T with a monitoring cycle that
  takes 2 s.
- When: 400 s elapse.
- Then: cycles started at T + 120 s, T + 240 s and T + 360 s, and at no other
  time (fixed rate measured from cycle start; none at start-up).
- And given: a cycle that raises an error; then: the error is logged and the
  next cycle still runs 120 s after the failed cycle started.

#### AT-OPS-034 — Server-status result for a monitor that never sets a message
- Covers: OPS-022, OPS-040
- Source: derived from OPS-022.
- Given: a running Core.
- When: the server-status `get` operation is called.
- Then: the entry with type `Active Blocks` has no message (null) and an
  empty stats list.

#### AT-OPS-035 — Metrics are discarded when the metrics service is disabled
- Covers: OPS-027, OPS-029
- Source: derived from OPS-029. (The Java implementation fails this test; see
  the quirk under OPS-029.)
- Given: none of the four enabling properties is set.
- When: 200 000 scalar-immediate metrics and 200 000 one-minute-average
  metrics are submitted.
- Then: every submission returns without error and without blocking; nothing
  is published; the memory held by the metrics service after the submissions
  is no greater than before them.

#### AT-OPS-036 — Metric aggregation and percent formatting
- Covers: OPS-028
- Source: derived from OPS-028. Mean of 2 and 4 is (2 + 4) ÷ 2 = 3;
  0.25 × 100 = 25.
- Given: the metrics service enabled with a recording publisher.
- When: metric `X` is submitted as AVERAGE / 1 MINUTE with values 2 and 4;
  metric `Y` is submitted as SCALAR / IMMEDIATE with value 0.25 and "format
  as percent"; a null value is submitted for metric `Z`; then the publishing
  tasks run once after one minute.
- Then: exactly two data are published: `X` = 3 with unit `Count`, and `Y` =
  25 with unit `Percent`. Nothing is published for `Z`. A second run of the
  publishing tasks with no new submissions publishes nothing.

#### AT-OPS-037 — PID file
- Covers: OPS-042
- Source: derived from OPS-042.
- Given: `transitclock.core.pidDirectory` = `<tmp>/run/` (with trailing
  separator; the directory does not exist), agency id `1`.
- When: Core starts with process id P.
- Then: the file `<tmp>/run/1.pid` exists and its content is the decimal
  digits of P with no trailing newline.
- And given: `transitclock.core.pidDirectory` = `<tmp>/run` (no trailing
  separator); then the Java system writes `<tmp>/run1.pid` (quirk). A
  reimplementation that follows the SHOULD of OPS-042 writes
  `<tmp>/run/1.pid` in both cases.

### 6.3 Maintenance

#### AT-OPS-040 — Time until the next archive pass
- Covers: OPS-050
- Source: derived from OPS-050 step 1. `timeToArchive` `01:00:00` = 3600 s
  after midnight; sleep = 3600 − now, plus 86 400 when now > 3600.

| `timeToArchive` | Agency-local time now | `now` (s) | Sleep (s) |
|---|---|---|---|
| `01:00:00` | 00:30:00 | 1800 | 3600 − 1800 = 1800 |
| `01:00:00` | 01:00:00 | 3600 | 3600 − 3600 = 0 |
| `01:00:00` | 01:00:01 | 3601 | 3600 − 3601 + 86400 = 86399 |
| `01:00:00` | 23:00:00 | 82800 | 3600 − 82800 + 86400 = 7200 |
| `02:30` | 00:00:00 | 0 | 2 × 3600 + 30 × 60 = 9000 |

#### AT-OPS-041 — Archive description from the zip file path
- Covers: OPS-055
- Source: derived from OPS-055 (the rule applied character by character;
  the fourth `/` from the end is marked in the working column). The first
  four rows exercise the rule on paths without a doubled separator; the last
  four are paths of the form the program really builds.

| Zip file path | Text taken | Description |
|---|---|---|
| `/Logs/mbta/core/2014/12/20/dir.zip` | after `…/core/`: `2014/12/20` | `2014-12-20` |
| `C:\Logs\mbta\core\2014\12\20\dir.zip` | after `…/core/`: `2014/12/20` | `2014-12-20` |
| `/2014/12/20/dir.zip` | after the leading `/`: `2014/12/20` | `2014-12-20` |
| `a/b/dir.zip` | fewer than four `/`: whole path | `a-b-dir.zip` |
| `/Logs//mbta/core/2014/12/20/dir.zip` | after `…/core/`: `2014/12/20` | `2014-12-20` |
| `/Logs//a/b/c/dir.zip` | after the second `/` of `//`: `a/b/c` | `a-b-c` |
| `/Logs//mbta/core/dir.zip` | after the first `/` of `//`: `/mbta/core` | `-mbta-core` |
| `/Logs//mbta/dir.zip` | after the leading `/`: `Logs//mbta` | `Logs--mbta` |

The last two rows are the quirk under OPS-055; a reimplementation that
follows its SHOULD gives `mbta-core` and `mbta` for the directories
`mbta/core` and `mbta` under base directory `/Logs`.

#### AT-OPS-042 — An old day-directory is archived and removed
- Covers: OPS-052, OPS-053, OPS-054, OPS-055, OPS-057
- Source: derived from OPS-052 to OPS-057.
- Given: `<tmp>` is an absolute path with no symbolic link in it (quirk
  under OPS-052); base directory `<tmp>/Logs`; sub-directory `mbta/core`;
  `daysOld` = 90; the tree
  `<tmp>/Logs/mbta/core/2014/12/20/core.log` (10 bytes, modified 100 days
  ago) and `<tmp>/Logs/mbta/core/2014/12/20/avl.log.gz` (10 bytes, modified
  100 days ago); no other files; vault `test-vault`; vault-log directory
  `<tmp>/inv`; a double in place of the Glacier upload call of OPS-056 that
  returns archive id `ARCH1` and records what it was given.
- When: one archive call runs.
- Then:
  - the uploader was called once, with description `2014-12-20` and a zip
    whose entries are exactly `mbta/core/2014/12/20/core.log.gz` and
    `mbta/core/2014/12/20/avl.log.gz`;
  - `<tmp>/inv/test-vault_vault_log.txt` consists of the single line
    `test-vault, 2014-12-20, ARCH1` followed by a newline;
  - the directories `20`, `12`, `2014` and `core` under
    `<tmp>/Logs/mbta/` no longer exist (each became empty and was deleted;
    the starting directory is included), and `<tmp>/Logs/mbta` still exists.

#### AT-OPS-043 — Upload failure deletes nothing
- Covers: OPS-054
- Source: derived from OPS-054 step 2.
- Given: as AT-OPS-042 but the upload double returns no archive id.
- When: one archive call runs.
- Then: the directory `…/2014/12/20` still exists and contains
  `core.log.gz`, `avl.log.gz` and `dir.zip`; `core.log` no longer exists (it
  was compressed before the upload); no vault log file was written.

#### AT-OPS-044 — Recent files are left alone
- Covers: OPS-052
- Source: derived from OPS-052 (a file is old only when modified more than
  `daysOld` days before the call).
- Given: as AT-OPS-042 but both files were modified 10 days ago.
- When: one archive call runs.
- Then: the uploader was not called; both files exist unchanged
  (`core.log` is not compressed); no directory was deleted.

#### AT-OPS-045 — Which old files are compressed
- Covers: OPS-053
- Source: derived from OPS-053.
- Given: each file is old; each row is a separate case with its own directory.
- When: the compression step (OPS-053) handles the file. Zipping, uploading and
  deleting the directory (OPS-054) are not part of this test.

| File name | Size | Result |
|---|---|---|
| `core.log` | 10 bytes | replaced by `core.log.gz` |
| `core.log.gz` | 10 bytes | unchanged |
| `data.tar` | 10 bytes | unchanged |
| `logs.zip` | 10 bytes | unchanged |
| `empty.log` | 0 bytes | unchanged |

#### AT-OPS-046 — Second archive runs only when its vault is named
- Covers: OPS-051
- Source: derived from OPS-051.
- Given: `awsVaultName` = `v1`, `logFileSubDir` = `a`, and `logFileSubDir2`
  = `b`.
- When: an archive pass runs with `awsVaultName2` unset; and again with
  `awsVaultName2` = `v2`.
- Then: the first pass walks only `<base>/a` and uploads only to `v1`; the
  second pass walks `<base>/a` uploading to `v1`, then `<base>/b` uploading
  to `v2`.

#### AT-OPS-047 — Missing start directory
- Covers: OPS-052
- Source: derived from OPS-052 step 1.
- Given: the directory `<base>/<subDir>` does not exist.
- When: one archive call runs.
- Then: an error is logged; nothing is uploaded, created or deleted; the
  call returns normally.

### 6.4 Command-line programs

#### AT-OPS-050 — Schema generation for PostgreSQL
- Covers: OPS-070, OPS-071
- Source: existing test
  `transitclock/src/test/java/org/transitclock/applications/SchemaGeneratorTest.java`
  `generateEmitsPostgresDdl`
- Given: an empty output directory `<tmp>/ddl`; package
  `org.transitclock.db.webstructs`.
- When: schema generation runs for the PostgreSQL dialect.
- Then: the file `<tmp>/ddl/ddl_postgres_org_transitclock_db_webstructs.sql`
  exists, is not empty, and contains `create table` (ignoring case).

#### AT-OPS-051 — Schema generation for Oracle
- Covers: OPS-071
- Source: existing test `…/SchemaGeneratorTest.java` `generateEmitsOracleDdl`
- Given, When: as AT-OPS-050 for the Oracle dialect.
- Then: `<tmp>/ddl/ddl_oracle_org_transitclock_db_webstructs.sql` exists, is
  not empty, and contains `create table` (ignoring case).

#### AT-OPS-052 — Schema generation for MySQL
- Covers: OPS-071
- Source: existing test `…/SchemaGeneratorTest.java` `generateEmitsMysqlDdl`
- Given, When: as AT-OPS-050 for the MySQL dialect.
- Then: `<tmp>/ddl/ddl_mysql_org_transitclock_db_webstructs.sql` exists, is
  not empty, and contains `create table` (ignoring case).

#### AT-OPS-053 — Schema generation fails loudly when there is nothing to generate
- Covers: OPS-071
- Source: existing test `…/SchemaGeneratorTest.java`
  `generateThrowsWhenPackageHasNoEntities`
- Given: an empty output directory; package
  `org.transitclock.applications.does_not_exist`.
- When: schema generation runs for the PostgreSQL dialect.
- Then: it fails with an illegal-state error whose message contains
  `create table`.

#### AT-OPS-054 — SchemaGenerator command line
- Covers: OPS-071
- Source: derived from OPS-071.

| Arguments | Exit status | Files in the output directory |
|---|---|---|
| `-p org.transitclock.db.structs -o <tmp>/out` | 0 | `ddl_postgres_org_transitclock_db_structs.sql`, `ddl_oracle_org_transitclock_db_structs.sql`, `ddl_mysql_org_transitclock_db_structs.sql` |
| `-o <tmp>/out` (no `-p`) | 255, usage printed | none |
| `-p org.transitclock.db.structs` (no `-o`) | 255, usage printed | none |
| `-p org.transitclock.applications.does_not_exist -o <tmp>/out` | 1 | not specified |

- And: no file produced by the first row contains a line with `drop table`
  or `drop sequence`.

#### AT-OPS-055 — Generated schema applies cleanly to an empty database
- Covers: OPS-070, OPS-130
- Source: derived from OPS-130.
- Given: two empty PostgreSQL databases and the two PostgreSQL schema files
  (or the reimplementation's equivalent).
- When: each is applied with `psql -v ON_ERROR_STOP=1 -f <file>`.
- Then: both exit 0; the agency database contains every table that
  `01-domain-model-and-schema.md` (DATA-009) requires of the agency schema for
  the tiers the implementation has built, and the web database every table of
  the web schema; every table is empty.

#### AT-OPS-056 — CreateWebAgency stores an active agency
- Covers: OPS-073
- Source: derived from OPS-073. The database-name clauses and the duplicate
  clause were run against the Java program with a scratch HSQLDB database:
  exit status 0, 0 and 1.
- Given: an empty web schema in database `web` and another in database
  `web2` on the same server; `transitclock.db.dbType`, `dbHost`,
  `dbUserName` and `dbPassword` pointing at that server;
  `transitclock.db.dbName` not set; a database configuration file that
  supplies no connection URL.
- When: the program runs with arguments
  `1 core wmata postgresql db transitclock secret`.
- Then: exit status 0; standard output contains a line starting
  `Storing WebAgency [agencyId=1, hostName=core, active=true, dbName=wmata, dbType=postgresql, dbHost=db, dbUserName=transitclock, dbEncryptedPassword=`;
  the web agency table has exactly one row, with agency id `1`, host name
  `core`, active true, database name `wmata`, type `postgresql`, host `db`,
  user `transitclock`; the stored password is not the text `secret`.
  The web agency table of `web2` is empty.
- And when: the same command runs again; then: exit status is non-zero (1 in
  Java, from the uncaught constraint error) and the table still has exactly
  one row.
- And when: the command runs with `-Dtransitclock.db.dbName=web2`; then:
  exit status 0; the web agency table of `web2` has exactly one row, with
  agency id `1`; the table of `web` is unchanged.
- And when: the command runs without `-Dtransitclock.db.dbName` but with
  `-Dtransitclock.configFiles=<file>`, where `<file>` is a properties file
  holding `transitclock.db.dbName=web2`, against empty tables; then (Java):
  the file is not read and the row is stored in `web`.

#### AT-OPS-057 — CreateWebAgency argument count
- Covers: OPS-073
- Source: derived from OPS-073 and its quirk (`length <= 5` check).

| Number of arguments | Java behaviour | Exit status |
|---|---|---|
| 0 | usage on standard error | 255 |
| 5 | usage on standard error | 255 |
| 6 | array-index error, stack trace | 1 |
| 7 | stores the agency | 0 |
| 8 or more | stores the agency from the first seven, ignores the rest | 0 |

A reimplementation MUST exit non-zero and store nothing for every count
other than 7.

#### AT-OPS-058 — CreateAPIKey prints a parseable key line
- Covers: OPS-074, OPS-075
- Source: derived from OPS-074 and the extraction rule in `quickstart.sh`
  (`sed -nE 's/.*key=([^,]+),.*/\1/p' | tail -n1`).
- Given: an empty web schema; `transitclock.db.dbName` = `web`.
- When: the program runs with
  `-n ops -u http://localhost -e ops@example.org -p 555-0100 -d "Ops key"`.
- Then: exit status 0; standard output contains exactly one line of the form
  `ApiKey [applicationName=ops, key=<K>, applicationUrl=http://localhost, email=ops@example.org, phone=555-0100, description=Ops key]`
  where `<K>` is non-empty and contains no comma; applying the extraction
  rule to standard output yields `<K>`; the API key table has exactly one
  row, whose key is `<K>` and whose application name is `ops`; a request to
  the API using `<K>` is accepted (see `11-rest-api.md`).

#### AT-OPS-059 — CreateAPIKey with a missing option
- Covers: OPS-074
- Source: derived from OPS-074 and its quirk.
- Given: as AT-OPS-058.
- When: the program runs with `-n ops -u http://localhost -e ops@example.org
  -p 555-0100` (no `-d`).
- Then: no row is stored; the usage text is printed; no line matching
  `key=` is printed. In Java the exit status is 0 (quirk); a reimplementation
  MUST exit non-zero.

#### AT-OPS-060 — AVL report CSV export format
- Covers: OPS-076
- Source: derived from OPS-076. Epoch millisecond 1 466 437 800 000 is
  2016-06-20 15:50:00 UTC, which is 11:50:00 EDT (UTC−4).
- Given: `transitclock.core.timezone` = `America/New_York`; the agency
  database contains exactly two AVL reports:
  (vehicle `1234`, time 1466437800000, latitude 38.895, longitude −77.03625,
  speed 5.5, heading 90.0, assignment id `B100`, assignment type `BLOCK_ID`)
  and (vehicle `5678`, time 1466437830000, latitude 38.9, longitude −77.0,
  no speed, no heading, no assignment id, assignment type `UNSET`).
- When: the program runs with arguments
  `<tmp>/out/avl.csv "06-20-2016 11:00" "06-20-2016 12:00"`.
- Then: `<tmp>/out/avl.csv` exists (the directory was created) and consists
  of the header line followed by these two lines, in either order, each
  ending with a newline:

```
vehicleId,time,justTime,latitude,longitude,speed,heading,assignmentId,assignmentType
1234,06-20-2016 11:50:00.000 EDT,11:50:00,38.89500,-77.03625,5.5,90.0,B100,BLOCK_ID
5678,06-20-2016 11:50:30.000 EDT,11:50:30,38.90000,-77.00000,,,,UNSET
```

- And when: the arguments are
  `<tmp>/out/avl.csv "06-20-2016 11:00" "06-20-2016 12:00" 1234`; then the
  file is replaced and contains the header and only the `1234` line.
- And when: the end time is `06-20-2016 11:50`; then the file contains only
  the header (the end bound is exclusive and 11:50:00 is not < 11:50:00).

#### AT-OPS-061 — Date arguments accepted by the export
- Covers: OPS-076
- Source: derived from the format list in OPS-076, process time zone
  `America/New_York`. 11:50 EDT is 15:50 UTC.

| Argument | Parsed instant (UTC) |
|---|---|
| `06-20-2016` | 2016-06-20 04:00:00.000 |
| `06-20-2016 11:50` | 2016-06-20 15:50:00.000 |
| `06-20-2016 11:50:30` | 2016-06-20 15:50:30.000 |
| `06-20-2016 11:50:30.250` | 2016-06-20 15:50:30.250 |
| `06-20-2016 11:50:30 UTC` | 2016-06-20 11:50:30.000 |
| `not a date` | error; exit status 255 |

#### AT-OPS-062 — GTFS-realtime to CSV conversion writes one file per vehicle
- Covers: OPS-077
- Source: derived from OPS-077.
- Given: one feed file `<tmp>/vp.pb` holding three vehicle positions in this
  order: vehicle `A` at time t1, vehicle `B` at time t2, vehicle `A` at time
  t3; `transitclock.avl.gtfsRealtimeFeedURIs` = `file://<tmp>/vp.pb`
  (`<tmp>` is an absolute path);
  `transitclock.avl.csvFileOutputDir` = `<tmp>/csv`.
- When: the program runs.
- Then: `<tmp>/csv` contains exactly `A.csv` and `B.csv`; each starts with
  the header of OPS-076; `A.csv` has two data lines, for t1 then t3; `B.csv`
  has one, for t2.

#### AT-OPS-063 — China offset tool file set
- Covers: OPS-078
- Source: derived from OPS-078 and its quirk.
- Given: a directory `<tmp>/gtfs` containing `agency.txt`, `calendar.txt`,
  `calendar_dates.txt`, `routes.txt`, `shapes.txt`, `stops.txt`,
  `stop_times.txt`, `trips.txt`.
- When: the program runs with the argument `<tmp>/gtfs`.
- Then: `<tmp>/gtfs_mapOffset` contains exactly `agency.txt`, `calendar.txt`,
  `routes.txt`, `shapes.txt`, `stops.txt`, `stop_times.txt`, `trips.txt`
  (`calendar_dates.txt` is absent: quirk); the five copied files other than
  `shapes.txt` and `stops.txt` are byte-identical to the originals;
  `<tmp>/gtfs` is unchanged.

#### AT-OPS-064 — Database connectivity check
- Covers: OPS-072
- Source: derived from OPS-072.
- Given: an agency database with the agency schema applied and no AVL
  reports.
- When: `DbTest` runs with database properties pointing at it.
- Then: the log contains `Successfully connected to the database!`; exit
  status 0.
- And given: database properties pointing at a host that refuses
  connections; then: the log does not contain that line. In Java the exit
  status is still 0 (quirk); a reimplementation SHOULD exit non-zero.

#### AT-OPS-065 — Every documented program has an entry point
- Covers: OPS-080
- Source: derived from OPS-080 and `transitclock/pom.xml`.
- Given: a completed build.
- Then (Java): `transitclock/target/` contains `Core.jar`,
  `GtfsFileProcessor.jar`, `UpdateTravelTimes.jar`, `ScheduleGenerator.jar`,
  `RmiQuery.jar`, `SchemaGenerator.jar`, `CreateWebAgency.jar` and
  `CreateAPIKey.jar`, and each starts without a signature or class-version
  error when given `-h` or no arguments.
- Then (reimplementation): each program marked Core in the table of OPS-080
  has an equivalent command that prints usage and exits when asked for help.

### 6.5 Deployment

#### AT-OPS-070 — Database init script is idempotent
- Covers: OPS-116
- Source: derived from OPS-116 and `docker/postgres-init.sh`.
- Given: a PostgreSQL server with superuser `postgres` and an existing empty
  database `wmata` (`POSTGRES_USER` = `postgres`, `POSTGRES_DB` = `wmata`);
  `TRANSITCLOCK_DB_PASSWORD` = `pw1`.
- When: the init script runs.
- Then: exit status 0; role `transitclock` exists, can log in with password
  `pw1`, and owns database `wmata`; database `web` exists and is owned by
  `transitclock`.
- And when: the script runs again with `TRANSITCLOCK_DB_PASSWORD` = `pw2`.
- Then: exit status 0; `transitclock` can log in with `pw2` and not with
  `pw1`; there is still exactly one database named `web`; no data was
  dropped.

#### AT-OPS-071 — Database init script requires the password
- Covers: OPS-116
- Source: derived from `docker/postgres-init.sh`.
- Given: `TRANSITCLOCK_DB_PASSWORD` unset or empty.
- When: the init script runs.
- Then: exit status is non-zero; a message naming `TRANSITCLOCK_DB_PASSWORD`
  is printed; no role or database is created.

#### AT-OPS-072 — Web tier refuses to start without an API key
- Covers: OPS-115
- Source: derived from the `tomcat` service command in `docker-compose.yml`.
- Given: `TRANSITCLOCK_APIKEY` empty.
- When: the `tomcat` service command runs.
- Then: it prints a message saying that `TRANSITCLOCK_APIKEY` is not set and
  how to create a key, and exits with status 64 without starting the HTTP
  server.
- And given: `TRANSITCLOCK_APIKEY` = `abc`; then the HTTP server starts and
  the web UI's pages use the key `abc` for their API calls.

#### AT-OPS-073 — quickstart.sh argument handling
- Covers: OPS-120
- Source: derived from `quickstart.sh` argument parsing. No container is
  started in any of these cases.

| Invocation | Exit status | Output |
|---|---|---|
| `./quickstart.sh --help` | 0 | usage |
| `./quickstart.sh -h` | 0 | usage |
| `./quickstart.sh --bogus` | 1 | `unknown flag: --bogus`, then usage |
| `./quickstart.sh --avl-url http://x` | 1 | `--gtfs-zip is required`, then usage |
| `./quickstart.sh --gtfs-zip /nonexistent.zip` | 1 | `--avl-url is required`, then usage |
| `./quickstart.sh --gtfs-zip /nonexistent.zip --avl-url http://x` | 1 | `gtfs zip not found: /nonexistent.zip` |

#### AT-OPS-074 — quickstart.sh is idempotent
- Covers: OPS-120, OPS-130, OPS-131, OPS-132
- Source: derived from the sentinel logic in `quickstart.sh`.
- Given: a first run of
  `./quickstart.sh --gtfs-zip <feed.zip> --avl-url <url> --db-password pw`
  that completed with status 0.
- When: the same command runs again.
- Then: exit status 0; the images are not rebuilt; the schema is not
  re-applied; GTFS is not re-imported (the active configuration revision is
  unchanged); the web agency table still has one row; the API key table
  still has one row and `TRANSITCLOCK_APIKEY` in `.env` is unchanged; `core`
  and `tomcat` are running.

#### AT-OPS-075 — Core health check
- Covers: OPS-114, OPS-133
- Source: derived from the `core` health check in `docker-compose.yml`
  (interval 5 s, 30 retries, 30 s start period: 30 + 30 × 5 = 180 s).
- Given: runbooks 1 and 2 completed for the fixture feed.
- When: the `core` service starts.
- Then: within 180 s a TCP connection to port 2099 inside the container
  succeeds and the service is reported healthy; `tomcat` does not start
  before that.

#### AT-OPS-076 — Internal ports are not published
- Covers: OPS-112, OPS-114
- Source: derived from `docker-compose.yml` `ports` and `expose`.
- Given: the compose deployment running.
- Then: from the host, 127.0.0.1:8080 and 127.0.0.1:5432 accept connections;
  ports 2099 and 2098 are not reachable on any host interface; ports 8080 and
  5432 are not reachable on a non-loopback host interface.

### 6.6 Runbooks

These are end-to-end checks of the invariants of section 3.23. They need a
PostgreSQL server and the small GTFS fixture used by
`15-end-to-end-acceptance.md`; record counts are whatever that fixture
yields and are not asserted here.

#### AT-OPS-080 — Runbook 2: import activates a revision
- Covers: OPS-131
- Source: derived from OPS-131.
- Given: runbook 1 completed; the active-revisions record is absent or holds
  negative revisions.
- When: the GTFS import runs with activation (`-storeNewRevs`) and exits 0.
- Then: the agency database has exactly one active-revisions record; its
  configuration revision C ≥ 0 and travel-times revision T ≥ 0; route, trip,
  stop and block records exist with configuration revision C; travel-time
  records exist with travel-times revision T.
- And when: the import runs again with the same feed and activation; then the
  record names a configuration revision greater than C, and the records of
  revision C are still present.
- And when: the import runs without activation; then the active-revisions
  record is unchanged.

#### AT-OPS-081 — Runbook 3 is independent of runbook 2
- Covers: OPS-132
- Source: derived from OPS-132.
- Given: runbook 1 completed; no GTFS imported.
- When: the web agency and API key commands of runbook 3 run.
- Then: both exit 0 and the web database holds one agency and one key.

#### AT-OPS-082 — Runbooks 4 and 5: predictions are served
- Covers: OPS-110, OPS-133, OPS-134
- Source: derived from OPS-134 (the smoke test printed by `quickstart.sh`).
- Given: runbooks 1–3 completed; Core running against a vehicle-location
  feed that reports at least one vehicle on a route of the imported feed;
  the API tier running; key K from runbook 3.
- When: `GET /api/v1/key/K/agency/1/command/gtfs-rt/tripUpdates?format=human`
  is requested repeatedly for up to 3 minutes.
- Then: every response has status 200; at least one response contains a
  trip update entity.
- And when: the key in the URL is replaced by `wrong`; then the response is
  an error status, not 200 (see `11-rest-api.md`).

#### AT-OPS-083 — Runbook 6: travel-time update advances the travel-times revision
- Covers: OPS-135
- Source: derived from OPS-135 (new revision = previous + 1) and the exit
  statuses in the table of OPS-080. The date results were confirmed with
  `java.text.SimpleDateFormat` on JDK 21: `not-a-date` matches neither
  layout; `2016-06-20` matches `MM-dd-yy` leniently as 6 December 2187.
- Given: an agency database whose active-revisions record is
  (configuration revision C, travel-times revision T), with arrivals,
  departures and matches (the history TT-005 needs) stored for 06-20-2016.
- When: the travel-time update runs with the argument `06-20-2016` and
  exits 0.
- Then: the active-revisions record is (C, T + 1); travel-time records exist
  with travel-times revision T + 1; the records of revision T are still
  present. (This is the required result. With the sample configuration's
  schema mode `update` on PostgreSQL the Java job can hang instead: Quirk
  under TT-060 in `09-travel-times-and-prediction-accuracy.md`.)
- And when: the argument is `not-a-date`; then the exit status is 255 and the
  active-revisions record is unchanged.
- And when: the argument is `2016-06-20`; then (Java) the date is read as
  6 December 2187 (`03-utilities.md`, "Parsing dates and date-times"), no
  history is found for that day, the exit status is 0, no travel-time record
  is added and the active-revisions record is still (C, T + 1). A
  reimplementation that rejects such a date, as that section recommends,
  exits non-zero instead; the active-revisions record is unchanged either
  way.
- And when: the program runs with no argument; then the exit status is 1
  (non-zero in a reimplementation) and the active-revisions record is
  unchanged.

#### AT-OPS-084 — Runbook 7: a running Core keeps its revision until restarted
- Covers: OPS-136
- Source: derived from OPS-136.
- Given: Core running on configuration revision C and serving predictions.
- When: a GTFS import with activation completes, making the active
  configuration revision C′ > C.
- Then: without a restart, Core still reports configuration revision C (see
  `10-service-interfaces.md`, configuration service) and the API keeps
  returning status 200 for the request of AT-OPS-082.
- And when: Core is restarted; then it reports configuration revision C′.

#### AT-OPS-085 — Two agencies behind one API
- Covers: OPS-111
- Source: derived from OPS-111.
- Given: two agency databases, each with an imported feed; two engines, one
  per agency; web agencies `1` and `2` registered; one API endpoint; key K.
- When: `…/key/K/agency/1/command/gtfs-rt/vehiclePositions` and
  `…/key/K/agency/2/command/gtfs-rt/vehiclePositions` are requested after
  each engine has processed a report of a vehicle of its own agency.
- Then: each returns status 200 with the vehicles of its own agency only.
  (When API-120 is implemented, `…/command/routes` likewise lists only the
  routes of the agency's own feed.)
- And when: the engine for agency `2` is stopped; then requests for agency
  `1` still return status 200, and a request for agency `2` that the feed cache
  does not answer (`command/predictions?rs=<route>%7C<stop>`, or the feed once
  more than `transitclock.api.gtfsRtCacheSeconds` have passed since it was last
  built) returns an error status.
- And when: a third agency is registered and its engine started; then within
  about 30 seconds (API-047) it is served, without restarting the engines of
  agencies `1` and `2`.

### 6.7 Continuous integration

#### AT-OPS-090 — Container smoke test
- Covers: OPS-140
- Source: derived from the "Docker smoke test" step of
  `.github/workflows/ci.yml`.
- Given: the web-tier image built from the current source; no Core and no
  database.
- When: the image is run with `TRANSITCLOCK_APIKEY=ci-smoke` and port 8080
  published.
- Then: within 60 s the server reports both applications deployed; within a
  further 30 s `GET http://localhost:8080/api/v1/key/ci-smoke/agency/1/command/routes`
  returns a response with a non-empty body (the status may be an error,
  since there is no database); neither the response nor the container log
  reports a class-version error, and the response does not report a failure
  to initialize the API application.

## 7. Open questions

Items 1, 2 and 4 are marked **Unverified** where they appear above; item 3
is a reading of the code that was not run.

1. **SchemaGenerator shaded-JAR failure (OPS-071).** The documentation says
   `java -jar SchemaGenerator.jar` fails with a class-loader problem and
   prescribes `mvn exec:java`. The exact error was not reproduced (builds
   were not run for this section). Candidate causes visible in the build
   file: the shade configuration merges no `META-INF/services` files, and
   the class scan uses the thread context class loader. The class itself runs
   correctly from a plain class path. Resolve by running the JAR. It does not affect a Go port.
2. **Metrics from short-lived programs (OPS-030).** Whether the metrics
   submitted by the GTFS import and the travel-time update are ever published
   before the process exits (publishing runs once a minute on a background
   executor). Resolve by running an import with CloudWatch configured.
3. **Several agencies on one host (OPS-111).** Read from the code, not run:
   two Cores on one host share one registry port and differ in their
   secondary port (IPC-301, IPC-302; AT-IPC-099). Resolve by trial.
4. **API tier after a Core restart (Quirk under OPS-115).** The
   documentation reports that API calls fail until Tomcat is restarted when
   the Core container comes back with a new address. Not reproduced; the
   client looks the stub up again after a failed call (IPC-309). Resolve by
   recreating the Core container under a running API tier.
