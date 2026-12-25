# 02 — Configuration and runtime

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies how a TransitClock process is configured and how the
main long-running process, **Core**, starts, runs its background work, writes
to the database and stops. It covers:

- the configuration framework: where parameter values come from, the XML and
  properties file formats, precedence, typing, defaults and error handling;
- the agency identity, the process time zone and the settable clock;
- the Core startup sequence and the long-lived objects it creates;
- the module framework (named background workers started from configuration);
- database connection configuration;
- the asynchronous batched database write pipeline;
- log streams and the "e-mail" alert marker;
- the **complete catalogue of configuration parameters** for all three
  deployable modules (`transitclock`, `transitclockApi`, `transitclockWebapp`).

Derived from (paths relative to `transitclock/src/main/java/org/transitclock/`):
`config/**`, `configData/**`, `applications/Core.java`, `modules/**`,
`logging/**`, `db/hibernate/**`, `utils/SystemTime.java`,
`utils/SettableSystemTime.java`, `utils/SystemCurrentTime.java`,
`utils/TimeZoneSetter.java`, `utils/threading/NamedThread.java`,
`monitoring/PidFile.java`; the resources
`transitclock/src/main/resources/logback*.xml`, `hsql_hibernate.cfg.xml`,
`testConfig.xml`, `ehcache.xml`; the samples `docs/examples/*`,
`transitclockPipelineTests/src/test/resources/transitclockConfigHsql.xml`,
`transitclockIntegration/src/main/resources/transitclockConfigHsql.xml`; and,
for the catalogue, every `new …ConfigValue(` expression in `*.java` in the
repository.

Left to other sections:

| Topic | Section |
|---|---|
| Table and entity definitions, `ActiveRevisions`, `Agency` | `01-domain-model-and-schema.md` |
| `Time` helpers, `IntervalTimer`, thread helpers other than thread naming | `03-utilities.md` |
| What each AVL module does | `05-avl-ingestion.md` |
| Contents and behavior of the in-memory caches reloaded at startup | `08-prediction-generation.md`, `09-travel-times-and-prediction-accuracy.md` |
| What each service interface (RMI server) does | `10-service-interfaces.md` |
| How the REST and web tiers load configuration at servlet start | `11-rest-api.md`, `13-web-ui-and-reports.md` |
| Other executables and their command-line options | `14-operations-and-tooling.md` |

The *behavior* controlled by a parameter is specified in the section that owns
the feature. The catalogue here is the index: name, type, default, unit,
declaring class, one-line effect and tier.

## 2. Concepts

**Property store.** A process-wide map from property name (string) to value
(string). In Java this is the JVM system-property table. Command-line
definitions (`-Dname=value`) populate it before the program starts;
configuration files add to it; typed parameters read from it.

**Parameter.** A named, typed configuration value declared in code together
with an optional default, a description and a "may be logged" flag. In Java
each parameter is a static object of a `ConfigValue` subclass
(`IntegerConfigValue`, `StringConfigValue`, …). The declaring class is the
Java class that holds that static object.

**Coded default.** The default written in the parameter declaration. A
parameter can have a non-null default, an explicit `null` default ("absent is
normal"), or **no default** ("absent is an error").

**Agency.** One transit operator's data set. One Core process serves exactly
one agency, identified by the agency ID (a short string such as `02` or `1`).

**Core.** The long-running process (`org.transitclock.applications.Core`) that
ingests vehicle locations and produces predictions. Also the name of the
singleton object inside that process that gives access to the shared services.

**Module.** A background worker with its own thread, identified by a class
name and started either unconditionally by Core or because its name appears in
`transitclock.modules.optionalModulesList`.

**Write pipeline.** The in-memory queues and writer threads
(`DataDbLogger`, `DbQueue`) through which Core stores high-volume records
(vehicle locations, matches, arrivals and departures, predictions, events)
without blocking the prediction path.

**Connection pool.** The object from which database sessions are obtained. In
Java it is a Hibernate `SessionFactory`, one per database name, built from a
*database configuration file* (a Hibernate `hibernate.cfg.xml`).

**E-mail marker.** A tag (`EMAIL`) attached to selected error log events to
say "an operator should be told about this".

**Service interfaces.** The remote-call endpoints Core exposes to the REST
tier (Java RMI servers).

## 3. Requirements

### 3.1 Configuration sources and precedence

**[RUN-001]** (Core) Every parameter value MUST be resolved through a single
process-wide property store of string names and string values. The store is
initialized with the properties defined on the command line
(`-D<name>=<value>` in Java). *Source: `config/ConfigValue.java`
`readValue()`.*

**[RUN-002]** (Core) At process start, before any parameter is resolved and
before the logging system is initialized, the process MUST read the property
`transitclock.configFiles`. If it is set, its value is split on the character
`;` and each resulting string is treated as a file path and loaded in listed
order (RUN-005). No trimming is applied to the paths. In Java this applies to
`Core`, `GtfsFileProcessor`, `UpdateTravelTimes`, `ScheduleGenerator` and
`RmiQuery`; the other programs of `14-operations-and-tooling.md` do not read this
property. A reimplementation MAY read it in every program. *Source:
`config/ConfigFileReader.java` `processConfig()`; `applications/Core.java`
static initializer.*

**[RUN-003]** (Extended) After the files of RUN-002, if a resource named
`transitclock.properties` is bundled with the program (Java: on the class
path), it MUST be loaded as a properties file (RUN-007). *Source:
`ConfigFileReader.processConfig()`.*

**[RUN-004]** (Core) Loading a file MUST add a property to the store only if
no property of that name is present. A file never overwrites an existing
value. The resulting precedence, highest first, is:

1. a property defined on the command line (or put into the store by the
   program before files are loaded);
2. the first file in `transitclock.configFiles` that defines the name;
3. later files in `transitclock.configFiles`, in order;
4. the bundled `transitclock.properties`;
5. the coded default of the parameter.

Within one XML file, when the same element path occurs more than once, the
first occurrence in document order wins. *Source:
`ConfigFileReader.processChildren()`, `readPropertiesConfigFile()`.*

**[RUN-005]** (Core) The format of a configuration file is chosen by its name:
a name that ends with the exact characters `.xml` (case-sensitive) is XML
(RUN-006); any other name is a properties file (RUN-007). Each file load first
writes the line `Processing configuration file <name>` to standard output.
*Source: `ConfigFileReader.processConfig(String)`.*

**[RUN-006]** (Core) An XML configuration file MUST be mapped to properties as
follows.

1. Parse the file as an XML document. Attributes, comments and processing
   instructions are ignored.
2. Walk the element tree depth-first in document order, starting with the root
   element, keeping the list of element names on the path from the root to the
   current element. **The root element's name is the first component.**
3. If the current element has at least one child element, descend into its
   children; its own text is ignored.
4. Otherwise the element is a leaf. Its property name is the path names joined
   with `.`; its value is the element's whole text content with leading and
   trailing whitespace removed. Apply RUN-004.

An empty leaf (`<modules></modules>` or `<modules/>`) therefore defines a
property (`transitclock.modules`) whose value is the empty string. There is no
list syntax in XML: a list-valued parameter is written as one text value with
`;` separators (RUN-023). *Source: `ConfigFileReader.readXmlConfigFile()`,
`processChildren()`, `hasChildNodesThatAreElements()`.*

> **Quirk — the root element must be `transitclock`.** Because the root name
> is part of every property name, a file whose root is anything else defines
> properties that no `transitclock.*` parameter reads, with no warning. The
> bundled `transitclock/src/main/resources/testConfig.xml` and the Javadoc of
> the config package still use `<transitime>` and are therefore inert. A
> reimplementation MUST keep the naming rule (existing files depend on it) and
> SHOULD warn when the root is not `transitclock`. Conversely, the thirteen
> parameters whose names do not start with `transitclock.` (last group of the
> catalogue) cannot be set from the same XML file as the others; they need a
> second file, a properties file or the command line.

**[RUN-007]** (Core) A properties configuration file uses the Java
`.properties` text format (`key=value` or `key:value` lines, `#` and `!`
comments, backslash line continuation and escapes). Each key is a full
property name. For every key not already in the store (RUN-004) the value is
stored and the line `Setting property name <name> to value <value>` is written
to standard output. The file is decoded as ISO-8859-1 (other characters are
written as `\uXXXX` escapes). When a key occurs more than once in one
properties file the **last** occurrence is the one stored — the opposite of an
XML file, where the first occurrence wins (RUN-004) — because the whole file
is parsed into a table before any property is stored. *Source:
`ConfigFileReader.readPropertiesConfigFile()` (`java.util.Properties.load(InputStream)`).*

> **Security note.** A reimplementation SHOULD NOT copy that standard-output
> line, and MUST NOT print the value of a secret parameter.
>
> **Quirk.** The `.properties` format strips whitespace before a value but
> keeps trailing whitespace, and boolean and string parameters do not trim
> (RUN-022). `transitclock.avl.shouldProcessAvl=true ` with a trailing space
> therefore reads as `false`. A reimplementation MAY trim.

**[RUN-008]** (Core) A configuration file that cannot be read or parsed MUST
NOT stop the process. For an XML file the message
`Error parasing XML file "<name>" : <reason>` and a stack trace are written to
standard error and none of the file's properties are stored. For a properties
file the message `Exception occurred reading in fileName <name> . <reason>` is
written to standard error. In both cases loading continues with the next file,
and the process runs with whatever properties it has (ultimately the coded
defaults). *Source: `ConfigFileReader.readXmlConfigFile()`,
`readPropertiesConfigFile(String)`, `processConfig()`.*

> **Quirk — one parse error is fatal.** Only I/O errors are caught for a
> properties file. A properties file containing a malformed `\uXXXX` escape —
> in practice any backslash followed by `u`, such as the Windows path in
> `transitclock.gtfs.dirName=C:\users\gtfs` — makes the Java parser raise
> an argument error (`Malformed \uxxxx encoding.`) that nothing catches. For
> Core it is raised while the Core class is being initialized, so the process
> ends before `main` runs. A reimplementation SHOULD report such a file like
> any other unreadable file and continue.

> **Quirk.** A mistyped path in `transitclock.configFiles` therefore produces
> a process that starts with defaults — typically one with no agency ID
> (RUN-041). A reimplementation MAY make a missing or malformed file named in
> `transitclock.configFiles` fatal; if it does, it must say so in its
> operator documentation.

**[RUN-009]** (Core) Property names are not validated. A name that no
parameter declares is stored and otherwise ignored, without any message.
Values stored from configuration files are visible to every reader of the
property store, not only to typed parameters; the shipped configuration relies
on this for `transitclock.logging.dir`, `logback.timezone` and the other
properties of section 4.2. *Source: `ConfigFileReader` class comment;
`transitclock/src/main/resources/logback.xml`.*

> **Quirk.** Both checked-in HSQL sample files set
> `<schedBasedPreds><beforeStartTimeMins>` (the parameter is
> `…beforeStartTimeMinutes`) and `<find><dwelltime>`, `<find><fuzzytime>`
> (read by nothing). They are silently ignored. A reimplementation SHOULD log
> a warning for `transitclock.*` names it does not recognize.

**[RUN-010]** (Core) A single file can also be loaded explicitly by name
(`ConfigFileReader.processConfig(fileName)`), with the rules of RUN-004 to
RUN-007. A null name loads nothing. In this form the name is **not** split on
`;`, and an XML parse error is reported to the caller as an error rather than
swallowed. This is the entry point used by the `-c <file>` option of the
command-line tools (`14-operations-and-tooling.md`) and by the REST and web
tiers, which pass the value of their `transitime_config_file_location`
deployment parameter (shipped as `${transitclock.configFiles}`). *Source:
`ConfigFileReader.processConfig(String)`; `web/ReadConfigListener.java`.*

> **Quirk.** Because the explicit form does not split on `;`, a
> multi-file `transitclock.configFiles` value works for Core but not for the
> REST and web tiers, where the whole string is taken as one file name and
> fails to load.

**[RUN-011]** (Core) The Core executable accepts exactly these command-line
options; it has no configuration-file option (configuration files are named
only through `transitclock.configFiles`):

| Option | Argument | Effect |
|---|---|---|
| `-h`, `--help` | none | Print usage to standard output and exit with status 0. |
| `-configRev` | integer | Use this configuration revision instead of the active one in the database (RUN-056). |

An option that cannot be parsed prints a stack trace and exits with status −1
(255 as seen by a shell). *Source: `Core.processCommandLineOptions()`,
`Core.main()`.*

**[RUN-012]** (Core) Configuration is read once. No file is watched or
re-read, and there is no operation that changes a parameter after it has been
resolved (RUN-020). Only the logging configuration is re-read at run time: the
bundled `logback.xml` asks the logging library to re-scan the logging
configuration file every 30 seconds. *Source: `config/package-info.java`
("only read in at application startup"); `logback.xml` `scan="true"
scanPeriod="30 seconds"`.*

> **Quirk.** `ConfigFileReader` exposes `readLock()` / `readUnlock()` and its
> comments describe re-reading parameters at run time. Nothing takes the lock
> on the read path and nothing re-reads. Ignore the lock.

### 3.2 Typed parameters

**[RUN-020]** (Core) Each parameter MUST be resolved exactly once, from the
property store, no earlier than the completion of RUN-002/RUN-003, and its
value MUST then stay constant for the life of the process. In Java the
resolution happens when the declaring class is first used (static
initialization), which may be long after startup. A reimplementation MAY
resolve all parameters eagerly at startup. *Source: `ConfigValue`
constructors, `commonConstructor()`.*

> **Quirk.** Because resolution is lazy in Java, a property written to the
> store by the program after file loading but before the declaring class is
> first used does take effect (the test harness relies on this for
> `transitclock.core.agencyId`), whereas one written later is ignored. Code
> that touches a parameter class before the configuration files are loaded
> freezes that class's parameters at their defaults.

**[RUN-021]** (Core) Resolution of a parameter with name `N`:

1. Look up `N` in the property store.
2. If present, split the string on `;` into a list of elements. Trailing
   empty elements are dropped (Java `String.split` semantics): `"a;b;"` gives
   `[a, b]`, `"a;;b"` gives `[a, "", b]`, `";a"` gives `["", a]`, and the
   empty string gives one empty element `[""]`.
3. Convert the list to the parameter's type (RUN-022). If conversion
   succeeds, that is the value; stop.
4. If conversion fails with a number-format error, log the error
   `Exception <reason> occurred when converting parameter "N" value of <text> to a <TypeName>`
   and continue with step 5. `<TypeName>` is the Java class name, for example
   `IntegerConfigValue`.
5. If the parameter has no default (RUN-025), log the error of RUN-025.
6. The value is the coded default (which is null when there is none).

*Source: `ConfigValue.readValue()`.*

**[RUN-022]** (Core) Conversion by type:

| Type | Conversion of the element list | Failure |
|---|---|---|
| boolean | First element, lower-cased, **not trimmed**. True if it equals `true`, `t` or `1`; false for anything else, including the empty string. | never fails |
| int | First element, trimmed, parsed as a signed 32-bit decimal integer. | number-format error |
| long | First element, trimmed, parsed as a signed 64-bit decimal integer. | number-format error |
| float | First element, trimmed, parsed as a 32-bit IEEE float. | number-format error |
| double | First element, trimmed, parsed as a 64-bit IEEE float. | number-format error |
| string | First element, unchanged (not trimmed). | never fails |
| string list | The whole element list, each element unchanged. | never fails |
| class | First element, trimmed, looked up as a class name. | see RUN-029 |

"Trimmed" removes leading and trailing characters with code ≤ U+0020. Values
that arrive from an XML file have already been trimmed as a whole by RUN-006,
but individual list elements are never trimmed.

**No range validation is applied to any parameter.** The framework has no
minimum, maximum or set of allowed values: whatever converts is the value
(a negative batch size, a zero polling interval, an unknown database type).
Where a section gives a parameter a valid range, the check — if there is one
— is in the code that uses the value and is specified there.

The integer syntax is an optional `+` or `-` followed by decimal digits. The
float and double syntax is that of Java `Float.valueOf` / `Double.valueOf`:
an optional sign, then a decimal number with optional fraction and exponent
(`40`, `40.`, `.5`, `4e1`), a hexadecimal floating-point number, or exactly
`NaN` or `Infinity` (case-sensitive); a trailing `f`, `F`, `d` or `D` is
accepted and ignored (`40d` is 40.0). A reimplementation MUST accept the
plain decimal forms and MAY reject the others with the error of RUN-021
step 4. *Source:
`BooleanConfigValue`, `IntegerConfigValue`, `LongConfigValue`,
`FloatConfigValue`, `DoubleConfigValue`, `StringConfigValue`,
`StringListConfigValue`, `ClassConfigValue` — `convertFromString()`.*

**[RUN-023]** (Core) The list separator is `;` for every type and every
source (command line, XML, properties). Only string-list parameters use more
than the first element. *Source: `ConfigValue.readValue()` (`LIST_SEPARATOR`);
the `convertFromString()` of each parameter type.*

> **Quirk — string values are cut at the first `;`.** A string parameter set
> to `jdbc:x://h/db;a=b` or to `select 1;` resolves to `jdbc:x://h/db` or
> `select 1`. Coded defaults are not affected (the default of
> `transitclock.avl.dbQuery` ends with `;`). A reimplementation MUST copy this
> for string-list parameters and SHOULD NOT copy it for plain strings;
> if it does not, it must document the difference, because a value that
> worked truncated may behave differently whole.
>
> **Quirk.** A value consisting only of `;` characters splits to an empty
> list. A string-list parameter then resolves to the empty list, with no
> error. For every other type the Java code takes element 0 of the empty list
> and fails with an unhandled index error while initializing the declaring
> class (for a module class this is the uncaught error of the quirk under
> RUN-082). A reimplementation MUST NOT copy the failure; it MUST treat such a
> value as an empty string.

**[RUN-024]** (Core) A value that fails numeric conversion MUST NOT stop the
process: the error of RUN-021 step 4 is logged and the coded default is used.
*Source: `ConfigValue.readValue()`.*

**[RUN-025]** (Core) A parameter declared **without** a default that has no
valid configured value resolves to null (absent), and the following error MUST
be logged with the e-mail marker (RUN-162):
`When reading parameter "N" for agencyId=<agency ID> no valid value was configured and no default was specified so resulting value is null.`
A parameter declared with an explicit null default resolves to null with no
error. In the catalogue the two cases are shown as *none* and `null`.
*Source: `ConfigValue.readValue()`; the two-argument and three-argument
constructors.*

> **Quirk.** The error is raised when the declaring class is loaded, whether
> or not the feature that uses the parameter is active. For example, every
> GTFS import logs it for `transitclock.gtfs.stopCodeBaseValue`, and loading
> `GtfsRealtimeModule` logs it for `transitclock.avl.url`,
> `transitclock.avl.authenticationUser` and
> `transitclock.avl.authenticationPassword`, which that module does not need.
> A reimplementation SHOULD raise the error only when the value is required.

**[RUN-026]** (Core) When a parameter is resolved it MUST be logged at info
level on the configuration log stream (RUN-160), unless it is declared "not
loggable", in one of two forms:

```
Config param <N>="<value>" (the default value). <description>
Config param <N>="<value>" instead of the default of "<default>". <description>
```

The first form is used when the value equals the default (including both
null). A null is printed as `null`; a string list is printed as
`[a, b, c]`. `transitclock.db.dbPassword` is declared not loggable, and
nothing at all is logged for it. *Source:
`ConfigValue.commonConstructor()`; `configData/DbSetupConfig.java`.*

> **Security note.** A reimplementation SHOULD mask every secret parameter in
> the configuration log: passwords, API keys, tokens and secret keys.

**[RUN-027]** (Core) The same property name may be declared by more than one
component, each with its own default. Each declaration resolves independently
by RUN-021, so all see the same configured value but, when the property is
unset, each uses its own default. The catalogue lists such names once per
distinct default. *Source: for example `transitclock.prediction.data.kalman.maxdaystoseach`
in the two `KalmanPredictionGeneratorImpl` classes.*

**[RUN-028]** (Core) Parameter values are immutable after resolution and MAY
be read from any thread without locking. *Source: `ConfigValue.getValue()`
(`volatile` field, no setter).*

**[RUN-029]** (Legacy) A class-typed parameter whose configured value names a
class that cannot be found resolves to null, **not** to its default: the
conversion catches the "class not found" error itself, writes its stack trace
to standard error and returns null, so neither the conversion error of
RUN-021 step 4 nor the no-default error of RUN-025 is logged. What happens
next depends on the declaration, because the logging step of RUN-026 compares
the value with the default:

| Parameter | Default | After an unknown class name |
|---|---|---|
| `transitclock.predAccuracy.RtTranslator` | `null` | value null; logged as `… (the default value).` |
| `transitclock.avl.unmarshaller` | a class | value null; the comparison dereferences the null value and the declaring class (`custom/aws/AvlSqsClientModule`) fails to initialize |

These two are the only parameters of this type. A reimplementation that
implements either SHOULD log the conversion error and use the default.
*Source: `ClassConfigValue.convertFromString()` (`catch (ClassNotFoundException e) { e.printStackTrace(); } return null;`),
`ConfigValue.commonConstructor()` (`value.equals(defaultValue)` with a null `value`).*

### 3.3 Agency identity, time zone and clock

**[RUN-040]** (Core) The agency served by a process is named by
`transitclock.core.agencyId` (string, default `null`). It is used as:

- the database name when `transitclock.db.dbName` is not set (RUN-101);
- the directory component of log file paths (RUN-161);
- the file name of the process-ID file (RUN-051);
- the key under which Core's service interfaces are registered
  (`10-service-interfaces.md`);
- the agency argument passed to every module (RUN-080).

*Source: `configData/AgencyConfig.java`.*

**[RUN-041]** (Core) Creating the Core object when the agency ID is null MUST
fail without raising: the error `No agencyId specified for when creating
Core.` is logged and no Core object exists. A second attempt to create the
Core object in a process that already has one logs `Core singleton already
created. Cannot create another one.` and leaves the first in place. *Source:
`Core.createCore()`.*

> **Quirk — a missing agency ID is not fatal at the point where it is
> detected.** `Core.main` discards the result of the creation (step 7 of
> RUN-050) and goes on: by then the process-ID file `<pidDirectory>null.pid`
> has been written (step 3); step 8 constructs every optional module with a
> null agency ID; step 9 then fails in the first service interface with a
> null-dereference (the agency ID of the new interface object is compared
> with the null argument), which is the "abort" of RUN-050; the interface
> object has already been exported, and its binding as
> `null-PredictionsInterface` is already scheduled on a timer thread. The module
> threads started in step 8 keep running in a process that has no Core
> object. A reimplementation SHOULD treat a missing agency ID as fatal
> before step 3 and exit with a non-zero status.

**[RUN-042]** (Core) The process time zone MUST be set from the database, as
the first thing Core construction does after choosing the configuration
revision (RUN-056):

1. Read the active configuration revision from the database (not the
   `-configRev` override).
2. Read the agencies of that revision and take the first one's time zone
   (column `agencyTimezone`, a tz-database name; see
   `01-domain-model-and-schema.md`).
3. Make that zone the process default time zone. If there is no agency row
   the default reverts to the host's zone. A zone name the platform does not
   recognize yields GMT (Java `TimeZone.getTimeZone` semantics).
4. Discard every cached connection pool (RUN-102) so that connections opened
   from now on are created with the new default zone.

Steps 3 and 4 MUST complete before the transit configuration is loaded
(RUN-057) and before the write pipeline is created (RUN-058), because both
read or write timestamps through connections whose session time zone is fixed
when the connection is made. *Source: `Core` constructor;
`db/structs/Agency.java` `getTimeZoneFromDb()`.*

> **Quirk.** Step 1 always uses the active revision, even when `-configRev`
> selects a different one.
>
> **Unverified** — Which agency is "first" when a revision has several
> (Open question 2).
>
> **Quirk.** Database work done by `Core.main()` before the Core object is
> constructed (RUN-052, RUN-065) runs under the host's default zone. The cache
> reload constructs the Core object as a side effect (RUN-069), but only after
> its first query. On a host whose zone differs from the agency's, the first
> window of the trip history is therefore read with the wrong offset: its events
> are filed hours away from their real time, some under another day (observed).
> Do not copy this.
>
> **Porting note.** In Go there is no mutable process-wide zone to rely on.
> Load the agency `*time.Location` once and pass it explicitly; store and read
> timestamps as UTC instants. The "discard the pools" step exists only because
> the JDBC drivers capture the JVM default zone per connection.

**[RUN-043]** (Extended) `transitclock.core.timezone` (string, no default) is
**not** read by Core. It is applied only by executables that call
`TimeZoneSetter.setTimezone()`; in this repository that is
`AvlReportsFromDbToCsv` (`14-operations-and-tooling.md`). When set, the
process default zone becomes that zone; when unset, nothing changes.
*Source: `utils/TimeZoneSetter.java`.*

**[RUN-045]** (Core) Core MUST provide a clock, "system time", returning epoch
milliseconds, with two modes:

- **wall clock** (initial mode): returns the host's current time;
- **fixed**: after `setSystemTime(t)` is called, returns `t` on every call
  until `setSystemTime` is called again. The fixed clock does not advance by
  itself and there is no operation that returns to wall-clock mode.

`getSystemDate()` returns the same instant as a date object. Playback and
batch AVL modules call `setSystemTime(reportTime)` before processing each
vehicle location, so that all time-dependent logic sees the time of the data
rather than the time of the run. Logic in other sections that says "now" means
this clock unless it explicitly says "host clock". *Source:
`Core.getSystemTime()`, `getSystemDate()`, `setSystemTime()`;
`utils/SystemCurrentTime.java`, `utils/SettableSystemTime.java`.*

> **Quirk.** The following in this section use the host clock even in
> playback: the end of the startup cache-reload window (RUN-067), the
> throughput log of the write pipeline (RUN-141), and the timestamps in log
> lines.
>
> **Porting note.** The Java field holding the clock is neither synchronized
> nor volatile although it is written by a module thread and read by others.
> Use an atomic value.

### 3.4 Core startup

**[RUN-050]** (Core) `Core.main` MUST perform the following steps in this
order. "Abort" means: the error is logged and printed to standard error, none
of the later steps run, and the process is *not* explicitly terminated.

| # | Step | On failure |
|---|---|---|
| 1 | Load configuration files (RUN-002, RUN-003). This precedes logging initialization so that logging can be configured from those files. | RUN-008: continue |
| 2 | Parse the command line (RUN-011). | exit, status −1 |
| 3 | Write the process-ID file (RUN-051). | I/O error: log error, continue. Path without a directory component: abort (quirk under RUN-051) |
| 4 | Open one database session on the database named by `transitclock.db.dbName` (RUN-052). | abort |
| 5 | Reload caches from historical arrivals and departures (RUN-065 to RUN-069). | log `Failed to populate cache.`, continue |
| 6 | Register the shutdown action (RUN-075). | — |
| 7 | Create the Core object (RUN-055) if step 5 has not already done so. | An error raised while constructing it (RUN-056 to RUN-060): abort, except the load error of RUN-057, which exits. No agency ID: logged, **continue** with no Core object (quirk under RUN-041). Already created: logged, continue (RUN-069) |
| 8 | Start the optional modules in the order listed (RUN-084, RUN-082). | per module: log `Could not run module <name>`, continue (but see the quirk under RUN-082) |
| 9 | Start the service interfaces for the agency, in this order: Predictions, Vehicles, Config, ServerStatus, Commands, CacheQuery, PredictionAnalysis, HoldingTime (`10-service-interfaces.md`). | per interface: the error `For agencyId=<id> error occurred when constructing a RMI <ServerClass>` is logged with the e-mail marker; that interface is not available; the remaining interfaces **are still started** and startup completes |
| 10 | Return from `main`. The process keeps running because of its worker threads. | — |

Step 9 does not abort when an interface cannot be exported or registered
(port in use, registry unreachable): each interface object catches every
exception raised by its own construction, and starting an interface only
returns that object. `<ServerClass>` is the simple class name, for example
`PredictionsServer`. Step 9 aborts only on an error raised outside interface
construction, which in practice means the null agency ID of the quirk under
RUN-041. *Source: `Core` static initializer, `Core.main()`,
`Core.startRmiServers()`; `ipc/rmi/AbstractServer.java` constructor;
`ipc/servers/PredictionsServer.java` `start()` (the other seven are alike).*

> **Quirk.** What happens to the process after a failure depends on which
> threads exist by then (observed):
>
> | Failure | Process |
> |---|---|
> | step 3, no directory component in the path | ends, status **0** |
> | step 4, database unreachable or absent | ends, status **0** |
> | step 7, `-configRev` not an integer | ends, status **0** |
> | step 8, a module class whose static initialization fails (RUN-082) | stays alive; later modules and the service interfaces are not started |
> | step 9, no agency ID, a module configured | stays alive |
>
> Status 0 looks like a clean exit, so a supervisor that restarts only failed
> processes does not restart it. A Core none of whose service interfaces could
> be registered also stays alive, without any abort: it
> processes vehicle locations that no client can read. A reimplementation
> SHOULD exit with a non-zero status on any failure in steps 3 (other than an
> I/O error), 4 and 7, and SHOULD exit when a service interface cannot be
> started in step 9.

**[RUN-051]** (Extended) The process-ID file path is the string concatenation
`transitclock.core.pidDirectory` + agency ID + `.pid` — no path separator is
inserted. Missing parent directories are created. The file is created or
truncated and contains the process ID as decimal digits with no trailing
newline. If it cannot be written because of an I/O error (no permission, the
parent is a file, the disk is full), the error `Could not create PID file.
<reason>` is logged and startup continues. *Source: `Core.main()`;
`monitoring/PidFile.java`; `configData/CoreConfig.java`
`getPidFileDirectory()`.*

> **Quirk.** The default `/usr/local/transitclock/` ends with a separator, but
> the shipped `docker-compose.yml` and `docs/setup.md` pass
> `/var/run/transitclock`, which yields `/var/run/transitclock1.pid` for
> agency `1` — a file beside the intended directory. A reimplementation SHOULD
> join with a path separator.
>
> **Quirk.** Only I/O errors are caught. If the concatenated path has no
> directory component — `transitclock.core.pidDirectory` is the empty string,
> or a bare prefix such as `run_` (giving `run_1.pid`) — the Java code asks
> for the parent of the path, gets none, and fails with a null error that is
> not an I/O error. That error reaches the outer handler of `Core.main`:
> startup **aborts** at step 3 of RUN-050 with no file written, no database
> session, no Core object and no modules. A reimplementation SHOULD write the
> file in the current directory in that case.

**[RUN-052]** (Core) Step 4 of RUN-050 opens a session with the "no agency"
form of RUN-101, in which the database name is `transitclock.db.dbName` alone,
with **no** fallback to the agency ID. The session opened in step 4 is never
used and never closed; its only effects are to create the connection pool for
that name (creating any missing tables, RUN-106) and to abort startup when
the database cannot be reached. The cache reload of step 5 opens a second
session of the same kind, uses it for its queries and does not close it
either. *Source: `Core.main()` (the local variable `session` is not read
again), `Core.populateCaches()`, `HibernateUtils.getSession()`.*

> **Quirk.** With `transitclock.db.dbName` unset and no connection URL in the
> database configuration file, the name is null and the built URL ends in
> `/null` (RUN-103). `DbTest` and `AvlReportsFromDbToCsv` use the same form of
> session and have the same fault, and `ScheduleGenerator` reads its history
> without the fallback too (Quirk under TT-120). `docs/setup.md` §8 launches Core exactly that way while
> stating that the name falls back to the agency ID; the shipped
> `docker-compose.yml` does set `transitclock.db.dbName`.
> A reimplementation MUST use one rule everywhere: `transitclock.db.dbName`
> if set, else the agency ID.
> The launch of `docs/setup.md` §8 fails with `database "null" does not exist`
> and exit status 0 (observed on PostgreSQL with the sample database
> configuration).

**[RUN-055]** (Core) Creating the Core object performs RUN-056 to RUN-060 in
order and then publishes the object as the process singleton. Creation is
serialized: concurrent callers of "get the Core object" block until creation
finishes and all receive the same object. "Get the Core object" creates it on
first use if it does not exist (RUN-041 applies). `isCoreApplication()` is
true exactly when the singleton exists; code shared with offline tools uses it
to decide whether Core services are available. *Source: `Core.createCore()`,
`Core.getInstance()`, `Core.isCoreApplication()`.*

**[RUN-056]** (Core) Configuration revision. If `-configRev` was given, parse
it as an integer and use it; a non-integer aborts startup. Otherwise read the
active revisions from the database (`01-domain-model-and-schema.md`,
"ActiveRevisions") and use their configuration revision. If the active
revisions are not valid (either revision negative) the error
`ActiveRevisions in database is not valid. The configuration revs must be set
to proper values. <revisions>` is logged and startup **continues** with that
revision, so that an AVL feed can be tested before any GTFS data has been
imported. If the active revisions cannot be read because of a database error,
startup aborts. *Source: `Core` constructor.*

> **Porting note.** With an empty database (revisions −1, −1), and equally with
> `-configRev` naming a revision that does not exist, Core starts completely,
> with all eight service interfaces (observed).

**[RUN-057]** (Core) Transit configuration. After RUN-042, create the
in-memory snapshot of the agency's transit data (`DbConfig`, specified in
`04-gtfs-import.md`) for the chosen revision and load it. A database error while loading is **fatal**: it is
logged, written to standard error with its stack trace, and the process exits
with status −1. The snapshot keeps one database session open for the life of
the process for lazy loading; a background task runs
`transitclock.db.validateQuery` (string, default `"SELECT 1"`) on that session
every 60 seconds and logs `session test failure: <reason>` at error level when
it fails (it takes no other action). *Source: `Core` constructor;
`gtfs/DbConfig.java` `read()`, `ValidateSessionThread`.*

**[RUN-058]** (Core) Write pipeline. Create the write pipeline for the agency
(RUN-120) with "store" = `transitclock.db.storeDataInDatabase` (boolean,
default `true`) and "pause when filling" =
`transitclock.core.pauseIfDbQueueFilling` (boolean, default `false`; the
behavior it turns on, RUN-128, is Extended, and a Core-only reimplementation
passes false). This MUST happen after RUN-042. *Source: `Core` constructor.*

**[RUN-059]** (Core) Timeout handler. Construct the timeout-handler module
for the agency and start it (RUN-081). It is always started, independently of
`transitclock.modules.optionalModulesList`; its behavior is specified in
`06-matching.md`. *Source: `Core` constructor;
`core/TimeoutHandlerModule.java`.*

**[RUN-060]** (Core) Service-calendar and time helpers. Construct the
service-day helper (`ServiceUtils`) and the time-of-day helper (`Time`) from
the transit configuration. Each owns a calendar in the time zone of the first
agency, or in the process default zone when there is no agency. They are
specified in `03-utilities.md` and `06-matching.md`. *Source: `Core`
constructor; `core/ServiceUtils.java`, `utils/Time.java` constructors.*

**[RUN-061]** (Core) The Core object MUST give every component access to the
following process-wide objects. A Go reimplementation needs an equivalent of
each, however it chooses to pass them around.

| Object (Java accessor) | Created | Purpose |
|---|---|---|
| Transit configuration (`Core.getDbConfig()`) | RUN-057 | Read-only snapshot of routes, stops, trips, blocks, calendars for one configuration revision. |
| Write pipeline (`Core.getDbLogger()`) | RUN-058 | Asynchronous storage of generated records (3.8). |
| Timeout handler (`Core.getTimeoutHandlerModule()`) | RUN-059 | Receives every processed vehicle location; makes silent vehicles unpredictable. |
| Service-day helper (`Core.getServiceUtils()`) | RUN-060 | Which service IDs are active at an instant. |
| Time helper (`Core.getTime()`) | RUN-060 | Seconds-into-day and related conversions in the agency zone. |
| Clock (`Core.getSystemTime()`, `setSystemTime()`) | at construction | RUN-045. |
| Shared logger (`Core.getLogger()`) | class load | A logger named after the Core class, for code that has none of its own. |

Other process-wide singletons are created lazily on first use and are owned
by other sections: the vehicle-state store, the vehicle and prediction caches,
the AVL processor and executor, the match processor, the generator factories
(prediction, arrival/departure, headway, holding time), and the historical
caches of RUN-065. *Source: `applications/Core.java`.*

### 3.5 Startup cache reload

The historical caches hold recent arrivals and departures for the optional
prediction algorithms. Their structure and use are specified in
`08-prediction-generation.md` and `09-travel-times-and-prediction-accuracy.md`.
This subsection specifies only what Core loads into them at startup.

**[RUN-065]** (Extended) The reload reads rows of the arrivals/departures
table whose `time` lies in a window `[start, end]` (both bounds inclusive) and
replays each row into a cache's "put arrival/departure" operation. A cache
that does not exist (its factory returns nothing) is skipped. The reload runs
at step 5 of RUN-050 and any error in it ends the reload, is logged as
`Failed to populate cache.` and does not stop startup. *Source:
`Core.populateCaches()`, `Core.main()`.*

**[RUN-066]** (Extended) Explicit window. If
`transitclock.core.cacheReloadStartTimeStr` and
`transitclock.core.cacheReloadEndTimeStr` (strings, default `""`) are **both**
non-empty, they are parsed as date-times (`03-utilities.md`, "Time.parse";
the basic form is `MM-dd-yyyy HH:mm:ss`), as local times in the agency's zone,
and one window is loaded, in this order, into: (1) the trip history cache, (2) the frequency-based historical
average cache, (3) the per-stop arrival/departure cache. The schedule-based
historical average cache is **not** loaded in this mode. (Java parses the strings
in the host's zone; when that differs from the agency's, the loads cover wrong
and unequal windows. Do not copy this.) *Source: `Core.populateCaches()`.*

**[RUN-067]** (Extended) Day windows. Otherwise, with
`D = transitclock.cache.core.daysPopulateHistoricalCache` (int, default `0`,
days) and `T` = the host clock sampled at the start of each pass below (so
the three passes use windows that differ by the time the earlier passes
took), the windows are
`W(i) = [T − (i+1) days, T − i days]` for `i = 0 … D−1`, most recent first,
where "minus one day" is calendar-day subtraction in the process default time
zone (so a window spans 23 or 25 hours across a daylight-saving change). The
reload makes three passes:

1. for each window in order: trip history cache, then frequency-based
   historical average cache;
2. for each window in order: per-stop arrival/departure cache;
3. for each window in order: schedule-based historical average cache.

With the default `D = 0` nothing is loaded. *Source:
`Core.populateCaches()`.*

**[RUN-068]** (Extended) Per-cache details of the replay:

| Cache | Row order within a window | Row filter | Side effect |
|---|---|---|---|
| Trip history | unspecified (database order) | route passes the GTFS route filter (`transitclock.gtfs.routeIdFilterRegEx`) | — |
| Frequency-based historical average | sorted by the arrival/departure comparator (`08-prediction-generation.md`) | same route filter | — |
| Per-stop arrival/departure | ascending `time` | none | each row is also offered to the dwell-time model cache if one is configured; errors there are printed and ignored |
| Schedule-based historical average | sorted by the arrival/departure comparator | none | — |

*Source: `populateCacheFromDb()` in
`core/dataCache/ehcache/frequency/TripDataHistoryCache.java`,
`core/dataCache/frequency/FrequencyBasedHistoricalAverageCache.java`,
`core/dataCache/ehcache/StopArrivalDepartureCache.java`,
`core/dataCache/scheduled/ScheduleBasedHistoricalAverageCache.java`.*

**[RUN-069]** (Extended) The caches need the transit configuration while
replaying, and obtain it through "get the Core object", which creates the Core
object on first use (RUN-055). When the reload loads at least one row, the
Core object therefore already exists at step 7 of RUN-050, and that step logs
the "already created" error of RUN-041 harmlessly. *Source:
`populateCacheFromDb()` of the four caches of RUN-068 (each calls
`Core.getInstance()`); `Core.getInstance()`, `Core.createCore()`.*

> **Porting note.** Do not reproduce this ordering. Create the Core object
> first, then reload the caches, then start modules and service interfaces.
> Because windows are inclusive at both ends, a row exactly on a day boundary
> is replayed twice; a reimplementation MAY use half-open windows.

### 3.6 Shutdown

**[RUN-075]** (Extended) Core registers one action to run when the process is
asked to terminate (Java shutdown hook; SIGTERM/SIGINT in practice): close the
cache manager of the historical caches so that their on-disk tiers are flushed
(the bundled `ehcache.xml` persists them under `/usr/local/transitclock/cache/`).
It writes `Calling shutdown hook.`, `Closing cache...` and `Cache closed.` to
standard output, or `Cache close failed.` and a stack trace on error.
*Source: `Core.main()`; `core/dataCache/ehcache/CacheManagerFactory.java`;
`transitclock/src/main/resources/ehcache.xml`.*

**[RUN-076]** (Core) Nothing else is done at shutdown. In particular: modules
are not notified or joined; the write pipeline is **not** flushed, so records
still queued are lost (RUN-137); the process-ID file is not removed (a
reimplementation MAY remove it); service
interfaces are not unregistered.

Apart from an external signal, these code paths end a running Core process
(status −1 is 255 to a shell):

| Path | Status | Specified in |
|---|---|---|
| `-h` / `--help` on the command line; an unparseable command line | 0; −1 | RUN-011 |
| Database error while loading the transit configuration | −1 | RUN-057 |
| Startup aborted in step 3 or 4, or in step 7 by a `-configRev` that is not an integer | 0 | Quirk under RUN-050 |
| The trip patterns of a route are requested from a transit configuration that has not finished loading (RUN-057); the error `tripPatternsByRouteMap not set when getTripPatternsForRoute() called. Exiting!` is logged first | −1 | this row |
| Out of memory in a named thread | −1 | RUN-083 |
| Out of memory in a task of the bounded AVL executor | −1 | `03-utilities.md` |
| A batch or playback AVL module reaches the end of its input (`BatchCsvAvlFeedModule`, `BatchGtfsRealtimeModule`, `PlaybackModule`, `BarefootPlaybackModule`, `via.BatchCsvAvlFeedModule`) | 0 | `05-avl-ingestion.md` |
| `PlaybackModule` given a start or end time that cannot be parsed (an empty value where one is required included) or that is later than the wall clock (AVL-121) | −1 | `05-avl-ingestion.md` |
| `custom.bullrunner.BullrunnerPlaybackModule` given a start time that is in the future or cannot be parsed (Legacy) | −1 | this row |
| `calAmp.CalAmpAvlModule` cannot open its socket (Extended) | −1 | `05-avl-ingestion.md` |

None of these paths flushes the write pipeline either; the shutdown action of
RUN-075 does run, because all of them go through the normal JVM exit.
*Source: `Core.main()` (the shutdown hook is the only shutdown code); the
`System.exit(` calls under `transitclock/src/main/java/org/transitclock/`
in classes that run inside a Core process: `gtfs/DbConfig.java`,
`utils/threading/NamedThread.java`, `utils/threading/BoundedExecutor.java`,
`avl/PlaybackModule.java`, `avl/BatchCsvAvlFeedModule.java`,
`avl/BatchGtfsRealtimeModule.java`, `avl/BarefootPlaybackModule.java`,
`avl/via/BatchCsvAvlFeedModule.java`, `avl/calAmp/CalAmpAvlModule.java`,
`custom/bullrunner/BullrunnerPlaybackModule.java`.*

> **Porting note.** A reimplementation SHOULD do better: stop accepting
> vehicle locations, drain the write queues with a bounded timeout, then exit.
> This changes no stored data except that fewer records are lost.

### 3.7 Module framework

**[RUN-080]** (Core) A module is a unit of background work constructed with
one argument, the agency ID, and having one entry procedure, `run`, that
normally loops for the life of the process. *Source: `modules/Module.java`.*

**[RUN-081]** (Core) Starting a module runs its `run` procedure on a new
dedicated thread. The thread is named `<SimpleClassName>-<n>`, where
`<SimpleClassName>` is the module's class name without package and `<n>`
counts, from 1, the threads created so far in the process with that name
prefix. Thread names appear in log lines. *Source: `Module.start()`,
`Module.threadName()`; `utils/threading/NamedThread.java`
`threadNameWithCounter()`.*

**[RUN-082]** (Core) Starting a module **by name** (`Module.start(name)`)
resolves `name` as a fully qualified class name, constructs it with the agency
ID (RUN-040) and starts it (RUN-081), returning true. If the class does not
exist, is not a module, has no one-string constructor, or its constructor
fails, the error `Could not run module <name>` is logged with the cause and
false is returned; nothing is started. Core ignores the result, so one bad
name does not prevent the remaining modules, or Core, from starting. *Source:
`Module.start(String)`, `Module.start(String, String)`; `Core.main()`.*

> **Quirk.** Java catches only ordinary exceptions here, and so does
> `Core.main`. A Java *error* raised while the module class is being loaded
> and initialized — a static parameter that fails to resolve (the `;`-only
> value of RUN-023, the unknown class of RUN-029), or a class the module
> depends on that is missing — is caught by neither: the main thread ends
> with the error printed by the JVM, nothing is logged, the remaining modules
> are not started and **no service interface is started** (step 9 of RUN-050
> is never reached). The process stays up because of the threads already
> running. A reimplementation MUST treat every failure to construct a module
> as "log, continue".

**[RUN-083]** (Core) If a module's `run` procedure ends by raising an
unexpected error:

1. `Throwable "<message>" occurred at <date>` and the stack trace are written
   to standard error;
2. if the error is an out-of-memory condition, the error
   `OutOfMemoryError occurred in thread <thread> so terminating application for agencyId=<id>`
   is logged (without the e-mail marker) and the **process exits with status
   −1**, on the theory that a supervisor will restart it;
3. otherwise the error
   `Unexpected Throwable occurred which will cause thread <thread> to terminate for agencyId=<id>`
   is logged with the e-mail marker, and that module's thread ends.

A module that has ended is not restarted, and no other module is affected.
The same rule applies to every thread created through the named-thread
factory, including the writer threads of RUN-129 (a writer whose thread ends
this way leaves its queue undrained for the rest of the process). *Source:
`utils/threading/NamedThread.java` `run()`.*

> **Quirk.** Each module runs on a single-thread executor. When the worker
> thread dies, the executor may create a replacement worker through the same
> factory, so an idle thread with the next number (`<SimpleClassName>-2`) can
> appear; no module code ever runs on it. Whether it appears depends on
> whether the executor object, to which nothing holds a reference after the
> start, has already been reclaimed (the JDK shuts an unreferenced
> single-thread executor down, and a shut-down executor creates no
> replacement). Thread counts and the numbers in later thread names are
> therefore not part of the contract after a module has failed.
> *Source: `Module.start()` (`Executors.newSingleThreadExecutor`); JDK 21
> `ThreadPoolExecutor.processWorkerExit()`, `addWorker()`,
> `Executors.AutoShutdownDelegatedExecutorService`.*

**[RUN-084]** (Core) `transitclock.modules.optionalModulesList` (string list,
default empty) names the modules Core starts at step 8 of RUN-050. Elements
are separated by `;` (RUN-021); they are not trimmed; order is preserved;
a name listed twice is started twice. Core logs `Starting up optional modules
specified via transitclock.modules.optionalModulesList param:` when the list
is non-empty, or `No optional modules to start up.` when it is empty, and
`Starting up optional module <name>` before each start. *Source:
`configData/CoreConfig.java` `getOptionalModules()`; `Core.main()`.*

> **Quirk.** An element that is empty or has surrounding whitespace is passed
> to RUN-082 as is and fails there. In particular an *empty*
> `<optionalModulesList></optionalModulesList>` element resolves to a list
> holding one empty string (RUN-021 step 2), which logs
> `Could not run module ` once; omitting the element gives the empty default.
> A list written with a line break after each `;` fails for every name but
> the first. A reimplementation SHOULD trim elements and skip empty ones.

**[RUN-085]** (Core) Module names in configuration are Java class names. To
keep existing configuration files working, a reimplementation MUST accept, for
each module it implements, the fully qualified Java class name used by this
system (for example `org.transitclock.avl.GtfsRealtimeModule`), and MUST treat
a name it does not implement as RUN-082 treats a missing class. The modules
that exist, by owning section:

| Section | Module class names (all under `org.transitclock.`) |
|---|---|
| `05-avl-ingestion.md` | `avl.GtfsRealtimeModule`, `avl.PlaybackModule`, `avl.BatchCsvAvlFeedModule`, `avl.BatchGtfsRealtimeModule`, `avl.AvlJmsClientModule`, `avl.NextBusAvlModule`, `avl.TranslocAvlModule`, `avl.ZonarAvlModule`, `avl.WorkwaveAvlModule`, `avl.AmigoCloudAvlModule`, `avl.calAmp.CalAmpAvlModule`, `avl.BarefootPlaybackModule`, `avl.NextBusBarefootAvlModule`, `avl.via.*`, and the agency-specific modules under `custom.*` |
| `06-matching.md` | `core.TimeoutHandlerModule` (always started, RUN-059) |
| `08-prediction-generation.md` | `core.schedBasedPreds.SchedBasedPredsModule` |
| `09-travel-times-and-prediction-accuracy.md` | `core.predAccuracy.PredictionAccuracyModule`, `core.predAccuracy.PlaybackPredictionAccuracyModule`, `core.predAccuracy.NextBusPredictionAccuracyModule`, `core.predAccuracy.gtfsrt.GTFSRealtimePredictionAccuracyModule`, `custom.mbta.MbtaPredictionAccuracyModule` |
| `14-operations-and-tooling.md` | `monitoring.MonitoringModule`, `maintenance.ArchiveOldFilesModule`, `gtfs.GtfsUpdatedModule` |

*Source: `Module.start(String, String)` (`Class.forName(classname)`); every
subclass of `modules/Module.java` under `transitclock/src/main/java/org/transitclock/`.*

**[RUN-086]** (Core) There is no operation to stop, pause or query a module.
A module's lifetime is the process's lifetime (RUN-076). *Source:
`modules/Module.java` (its only public operations are the constructor,
`getAgencyId()`, `start()` and the two static `start` functions; the executor
that runs the module is not kept).*

### 3.8 Database connection configuration

**[RUN-100]** (Core) Database settings other than name, host, type, user and
password come from a *database configuration file* named by
`transitclock.hibernate.configFile` (string, default
`"hsql_hibernate.cfg.xml"`). The name is tried first as a file-system path;
if no such file exists it is looked up among the resources bundled with the
program. If neither exists the error `Could not load in hibernate config file
<name>` is logged and pool creation proceeds with no file settings (and will
normally fail for lack of a driver). The file is a Hibernate
`hibernate.cfg.xml`; the settings the shipped files use are listed in section
4.3. In that file a property may be written with or without the `hibernate.`
prefix (`connection.url` and `hibernate.connection.url` are the same
setting), and values are trimmed. *Source:
`HibernateUtils.createSessionFactory()`; `configData/DbSetupConfig.java`;
Hibernate 6.5.3 `LoadedConfig.addConfigurationValue()` (read from the jar).*

> **Quirk — the bundled fallback works only for an unpacked program.** The
> resource is located on the class path and then opened *as a file*. That
> works when the classes are in a directory (an IDE, the test harness). When
> the program runs from the shaded executable JAR, the resource's location is
> `jar:file:/…/Core.jar!/hsql_hibernate.cfg.xml`, no file of that name exists,
> and the `Could not load in hibernate config file` branch is taken. In the
> deployed form the default value of `transitclock.hibernate.configFile` is
> therefore unusable and a file-system path is required. A reimplementation
> that embeds a default file SHOULD make the fallback work.

**[RUN-101]** (Core) The database name for a request made on behalf of an
agency is `transitclock.db.dbName` (string, default `null`) if set, otherwise
the agency ID supplied by the caller. A request made with no agency (the
no-argument session form) uses `transitclock.db.dbName` only (see the quirk
under RUN-052). For a read-only request the suffix `-ro` is appended to the
name. *Source: `HibernateUtils.getSessionFactory()`, `getSession()`.*

**[RUN-102]** (Core) There is one connection pool per database name per
process. It is created on first request, cached, and recreated on the next
request if it has been closed. Creation is serialized. If creation fails, the
error `Could not create SessionFactory for dbName=<name>` is logged and the
failure is raised to the caller; nothing is cached. "Discard all pools"
(`clearSessionFactory()`) forgets every cached pool so that the next request
builds a new one; it is used after the time zone is set (RUN-042), when a
writer detects a lost connection (RUN-133), and when the transit
configuration replaces its long-lived session. *Source:
`HibernateUtils.getSessionFactory()`, `clearSessionFactory()`.*

> **Quirk.** Discarding does not close the old pools, so their connections
> stay open until the driver or the server drops them. A reimplementation
> SHOULD close what it discards.

**[RUN-103]** (Core) Connection URL. If the database configuration supplies a
non-empty `hibernate.connection.url`, it is used verbatim and
`transitclock.db.dbName`, `dbHost`, `dbType` and `socketTimeoutSec` have **no
effect** on the connection. "The database configuration" is, in increasing
priority: a property named `hibernate.connection.url` in the property store
(command line, or a configuration file: a properties file, or an XML file
whose root element is `hibernate`, RUN-006), then the database configuration
file of RUN-100. The file wins when both set it; the property
is honoured when the file does not. The same merge applies to every
`hibernate.*` property. Otherwise the URL is built:

```
url = "jdbc:" + dbType + "://" + dbHost + "/" + dbName
params = []
t = transitclock.db.socketTimeoutSec
if t is set and t != 0:
    if dbType == "mysql": t = t * 1000          # MySQL takes milliseconds
    params += ["connectTimeout=" + t, "socketTimeout=" + t]
if dbType == "postgresql":
    params += ["reWriteBatchedInserts=true"]
if params not empty: url += "?" + join(params, "&")
```

with `dbType` = `transitclock.db.dbType` (string, default `"mysql"`),
`dbHost` = `transitclock.db.dbHost` (string, default `null`; it may include
`:port`) and `dbName` from RUN-101. An unset host or name appears in the URL
as the literal text `null`. *Source: `HibernateUtils.createSessionFactory()`
(`config.getProperty("hibernate.connection.url")` after `config.configure(file)`).
The merge order is that of Hibernate 6.5.3, read from the jar:
`org.hibernate.cfg.Environment` copies the system properties when it is first
loaded; a new `Configuration` starts from those; `Configuration.configure(File)`
then puts the file's settings on top.*

> **Quirk.** The system properties are copied once, when the persistence
> library is first used. A `hibernate.*` property is therefore seen only if
> it was in the property store by then, which holds for the command line and
> for configuration files (they are loaded first, RUN-050 step 1) but not for
> a property set by the program later.

**[RUN-104]** (Core) Credentials. `transitclock.db.dbUserName` (string,
default `null`) and `transitclock.db.dbPassword` (string, default `null`, not
loggable), when set, override the user name and password of the database
configuration file. When a pool is created the line `For Hibernate factory
project dbName=<name> using url=<url> username=<user>, and configured
password` is logged at info level; the password is never logged. *Source:
`HibernateUtils.createSessionFactory()`.*

**[RUN-105]** (Extended) A read-only pool takes its URL from the property
`hibernate.ro.connection.url` of the database configuration (RUN-103 merge
order), under the pool name `<dbName>-ro` (RUN-101). The line `using read
only connection url <url>` is logged at info level. *Source:
`HibernateUtils.createSessionFactory(String, boolean)`,
`getSessionFactory(String, boolean)`.*

> **Quirk.** If that property is **absent**, creating the read-only pool
> fails: the Java code copies the missing value into the connection settings
> and that copy raises a null error. `Could not create SessionFactory for
> dbName=<dbName>-ro` is logged and the error is raised to the caller, as for
> any other failed creation (RUN-102). If the property is present but
> **empty**, the URL is built by RUN-103 with the name `<dbName>-ro`, a
> database that is unlikely to exist. A reimplementation MAY fall back to the
> read-write URL in both cases. (Hibernate 6.5.3 `Configuration.setProperty`
> stores into a `java.util.Properties`, which rejects a null value; read from
> the jar.)

**[RUN-106]** (Core) Every pool is configured with the same fixed set of
persistent record types, regardless of which database it connects to:
`ActiveRevisions`, `Agency`, `Arrival`, `AvlReport`, `Block`, `Calendar`,
`CalendarDate`, `ConfigRevision`, `DbTest`, `Prediction`, `Departure`,
`FareAttribute`, `FareRule`, `Frequency`, `Match`, `MonitoringEvent`,
`PredictionAccuracy`, `Route`, `Stop`, `StopPath`, `Transfer`,
`TravelTimesForStopPath`, `PredictionForStopPath`, `TravelTimesForTrip`,
`Trip`, `TripPattern`, `VehicleEvent`, `PredictionEvent`, `VehicleConfig`,
`VehicleState`, `HoldingTime`, `Headway`, and the web-tier types `ApiKey`,
`WebAgency`. Their tables are specified in `01-domain-model-and-schema.md`.
Because the shipped database configuration files set schema mode `update`
(section 4.3), creating a pool creates any of these tables that are missing —
in the agency database and in the web database alike. *Source:
`db/hibernate/AnnotatedClassesList.java`.*

> **Porting note.** Automatic schema update is a Hibernate feature. A Go
> reimplementation should ship explicit migrations and MUST be able to run
> against a schema created by the Java system (`01-domain-model-and-schema.md`).

**[RUN-107]** (Core) Deployment layout. Each agency has its own database,
served by its own Core process; by default the database is named after the
agency ID. The REST and web tiers connect to a separate database
(conventionally `web`, selected with `transitclock.db.dbName=web`) holding the
agency registry and API keys, and find each agency's Core through that
registry (`10-service-interfaces.md`, `13-web-ui-and-reports.md`). All
`transitclock.db.*` parameters are process-wide: one process cannot use
different hosts or credentials for different database names through this
mechanism. *Source: `HibernateUtils`; `docs/setup.md`; `docker-compose.yml`.*

### 3.9 Asynchronous database write pipeline

**[RUN-120]** (Core) Core MUST store generated records through a write
pipeline with this contract: a producer hands over one fully populated record
with `add(record)`; the call does not wait for the database; it returns true
if the record was accepted (or storage is disabled) and false if it was
dropped because the queue was full. Producers in this system ignore the
result. There is one pipeline per agency ID per process; a second request for
the same agency returns the existing pipeline and ignores the flags passed.
*Source: `db/hibernate/DataDbLogger.java` `getDataDbLogger()`, `add(…)`.*

**[RUN-121]** (Core) The pipeline consists of ten independent queues, one per
record type, each with its own writer (RUN-129). A record is routed by its
type as known at the call site:

| Queue (type label) | Records | Produced by (see) |
|---|---|---|
| `ArrivalDeparture` | arrivals and departures | `07-arrivals-departures-headways-holding.md` |
| `AvlReport` | vehicle locations | `05-avl-ingestion.md`, `06-matching.md` |
| `VehicleConfig` | first sighting of a vehicle ID | `10-service-interfaces.md` (vehicle cache) |
| `Prediction` | predictions selected for storage | `08-prediction-generation.md` |
| `Match` | matches not at a stop | `06-matching.md` |
| `PredictionAccuracy` | prediction accuracy samples | `09-travel-times-and-prediction-accuracy.md` |
| `MonitoringEvent` | evaluations of a monitor that is triggered or has just cleared (OPS-007) | `14-operations-and-tooling.md` |
| `VehicleEvent` | vehicle events | `06-matching.md` |
| `VehicleState` | per-report vehicle state snapshot | `06-matching.md` |
| `Object` (generic) | everything else: headways, holding times, per-stop-path predictions, prediction events | `07-…`, `08-…` |

The type label appears in log messages. *Source: `DataDbLogger` constructor
and `add` overloads.*

**[RUN-123]** (Core) When the pipeline was created with "store" false
(`transitclock.db.storeDataInDatabase` = false), `add` MUST return true and
discard the record. The queues, writers and the connection pool are still
created. This switch is all-or-nothing; selective suppression (for example
`transitclock.core.onlyNeedArrivalDepartures`,
`transitclock.core.maxPredictionTimeForDbSecs`) is done by the producers.
*Source: `DbQueue.add()`.*

**[RUN-124]** (Core) Each queue is a bounded first-in-first-out queue with
capacity 500 000 records (a coded constant). `add` never blocks on a full
queue: the record is dropped, `add` returns false, and this error is logged
(without the e-mail marker) for every dropped record:
`DataDbLogger queue is now completely full for projectId=<agency>and type <label>. LOSING DATA!!! Failed to store object=[<record>]`.
*Source: `DbQueue.QUEUE_CAPACITY`, `DbQueue.add()`.*

> **Quirk.** `DataDbLogger` also declares an unused queue of capacity
> 5 000 000 and an unused "class names in queue" helper. Ignore them.

**[RUN-125]** (Extended) The **fill level** of a queue is
`1.0 − remaining / (size + remaining)`, where `remaining` = 500 000 − size,
computed in 64-bit floating point in exactly that form: one division, then
one subtraction from 1.0. This is size ÷ 500 000 only approximately — for
size 100 000 it is 0.19999999999999996, not 0.2 — and the comparisons of
RUN-126 to RUN-128 are made on the value as computed, so a reimplementation
MUST use the same expression (AT-RUN-068, AT-RUN-069). The **level index** of a level `x` is the number of
thresholds in `[0.5, 0.8, 1.0]` that are ≤ `x`: 0 below 50 %, 1 from 50 %, 2
from 80 %, 3 at 100 %. Each queue remembers the level index at which it last
alerted (initially 0) and the maximum level seen since its last "emptying"
alert (initially 0). *Source: `DbQueue.queueLevel()`, `indexOfLevel()`.*

**[RUN-126]** (Extended) Rising alert. After each `add` (accepted or not)
with storage enabled, compute the level and its index. If the index is
greater than the remembered index, remember it and log, with the e-mail
marker, either

- if the record was accepted:
  `DataDbLogger queue filling up  for projectId=<agency> and type <label>. It is now at <P>% capacity with <N> elements already in the queue.`
  where `<P>` is the level × 100 with one decimal place and `<N>` the queue
  size; or
- if the record was dropped:
  `DataDbLogger queue is now completely full for projectId=<agency>. LOSING DATA!!!`.

Then update the maximum level. *Source: `DbQueue.add()`.*

> **Quirk.** The add that fills the queue is itself accepted and raises the
> index to 3 with the "filling up … 100.0% capacity with 500000 elements"
> text. Later adds are dropped at index 3, which is not a rise, so the
> "completely full … LOSING DATA!!!" alert of the second bullet is in practice
> never sent; data loss is reported only by the unmarked per-record error of
> RUN-124. A reimplementation SHOULD send one marked alert when the first
> record is dropped after a period without drops.

**[RUN-127]** (Extended) Falling alert. After **every** drain that removed at
least one record (RUN-130 step 2) — that is, once per batch, with the level
of the queue as that batch left it — compute `i = index(level + 0.10)`. If
`i` is less than the remembered index, log with the e-mail marker
`DataDbLogger queue emptying out somewhat  for projectId=<agency> and type <label>. It is now at <P>% capacity with <N> elements already in the queue. The maximum capacity was <M>%.`
(`<P>` = level × 100 and `<M>` = maximum level × 100, each with one decimal;
`<N>` = the queue size read again at that moment), set the remembered index
to `i` and reset the maximum level to the current level. The 0.10 margin
prevents a flood of alerts when the level oscillates around a threshold.

`level + 0.10` is a 64-bit floating-point sum and the comparison with the
thresholds is strict (`x < 0.5`, `x < 0.8`), so the sizes at which the alert
fires are not symmetric: at size 350 000 the level is 0.7 and `0.7 + 0.10` is
0.7999999999999999, which is below 0.8 (index 1); at size 200 000 the level
is 0.4 and `0.4 + 0.10` is exactly 0.5, which is not below 0.5 (index 1), so
the drop to index 0 is first seen one batch later. A reimplementation MUST
compute `level` as in RUN-125 and add the constant 0.10 in float64; exact
arithmetic would move the first of these alerts by one batch. *Source:
`DbQueue.drain()`, `queueLevel()`, `indexOfLevel()`.*

> **Porting note.** The alert bookkeeping is shared, unsynchronized, between
> producer threads and the writer thread. Exact alert counts under races are
> not part of the contract; guard the state with a mutex.

**[RUN-128]** (Extended) Pause when filling. If the pipeline was created with
"pause when filling" true and, after an `add`, the level is greater than 0.2,
the calling thread MUST sleep 10 seconds before `add` returns (and the info
line `Pausing thread adding data to DataDbLogger queue so that queue can be
cleared out. …` is logged). This is for batch runs that generate data much
faster than real time. *Source: `DbQueue.add()`.*

> **Quirk.** The code comment says 25 %; the code tests 20 %. The sleep
> happens on every `add` while above the limit, not once.

**[RUN-129]** (Core) Each queue has exactly one writer, a dedicated thread
named `DbQueue-<n>` (RUN-081 naming; the ten queues are created in the order
of the table in RUN-121, so `DbQueue-1` writes arrivals/departures and
`DbQueue-10` the generic queue). The writer repeats RUN-130 forever. If a
batch attempt raises anything not handled by RUN-131, the error
`Error writing data to database via DataDbLogger. Look for ERROR in log file
to see if the database classes were configured correctly. Error: <reason>` is
logged, the writer sleeps 1 second and continues. *Source: `DbQueue`
constructor, `processData()`.*

**[RUN-130]** (Core) One batch attempt:

1. Open a database session and begin a transaction.
2. Drain: remove up to `B` records from the head of the queue without
   waiting, where `B` = `transitclock.db.batchSize` (int, default `100`),
   read on every attempt. If the queue was empty, sleep 1 000 ms and try
   again, until at least one record is obtained. Then apply RUN-127.
3. Insert each record of the batch, in queue order, in the open transaction.
   Records are always inserted, never updated or merged.
4. Commit and close the session.

A batch is therefore between 1 and `B` records and never waits to fill: under
light load each record is committed within about one second of being added;
under heavy load batches are full. *Source: `DbQueue.drain()`,
`processBatchOfData()`.*

> **Quirk.** The transaction is opened *before* the drain, so an idle writer
> holds an open transaction on a pooled connection indefinitely. A
> reimplementation SHOULD drain first and then open the transaction.
>
> **Quirk.** `B` is not validated (RUN-022). With `B = 0` the drain removes
> nothing, so step 2 sleeps and retries forever: no record of any queue is
> ever written and no error is logged. With `B < 0` every attempt fails
> before step 1 with an argument error, which RUN-129 logs (`Error writing
> data to database via DataDbLogger. …`) and retries after 1 second, again
> forever. In both cases the queues fill and then drop records (RUN-124). A
> reimplementation SHOULD refuse to start with `B < 1`.

**[RUN-131]** (Core) If any of steps 1, 3 or 4 of RUN-130 fails with a
database error, the batch as a whole is treated as not stored and every
record of it MUST be retried individually, in order, by RUN-132. Before the
retries:

- if the root cause is a connection loss (RUN-133), handle it as specified
  there;
- otherwise roll back the transaction and close the session (errors from
  either are logged and ignored) and log
  `<ErrorClass> for database for project=<agency> when batch writing objects: <root cause message>. Will try to write each object from batch individually.`
  followed, for an SQL syntax error, by ` SQL="<statement>"`.

*Source: `DbQueue.processBatchOfData()`.*

> **Quirk.** If the failure is in step 1 (no connection can be obtained) the
> batch is empty, nothing is retried, and the writer loops immediately with no
> delay of its own. A reimplementation SHOULD wait 1 second before the next
> attempt in that case.

**[RUN-132]** (Core) Individual write of one record: open a session, begin a
transaction, insert, commit; always close the session. On a database error:

- if the error is of the **connection class** — the driver or pool reports
  that the database cannot be reached, or the error cannot be classified at
  all (Hibernate `JDBCConnectionException` or `GenericJDBCException`) — log
  `Encountered database connection exception so will sleep for 1000 msec and
  will then try again.`, sleep 1 second and retry the same record, without
  limit;
- otherwise (constraint violation such as a duplicate key, invalid data, SQL
  syntax error) the record is **dropped** and the writer moves on.

> **Quirk (Java defect; do not copy).** In Java the "keep trying" state
> belongs to the record and is cleared only by a successful write. Once one
> attempt for a record has failed with a connection-class error, every later
> failure of that record is retried: a connection-class one after the
> 1-second sleep, any other one immediately, each logged with
> `Will keep trying. `. A record that first meets a connection error and then
> keeps failing for another reason blocks its queue's writer in a tight loop.
> A reimplementation MUST classify each attempt on its own, as the two rules
> above say.

In both cases the error
`<ErrorClass> when individually writing object <record>. [Will keep trying. ]msg=<root cause message>`
is logged. The consequence is that one bad record in a batch costs one failed
batch transaction plus one transaction per record, and loses only the bad
record.

With the persistence library in the build (Hibernate 6.5.3) the class of a
database error is chosen from the SQLSTATE the driver reports, unless the
dialect or the JDBC exception type classifies it first:

| SQLSTATE class (first two characters) | Hibernate class | Treatment here |
|---|---|---|
| `08` (connection) | `JDBCConnectionException` | retry forever |
| `23`, `27`, `44` (integrity: duplicate key, not-null, foreign key) | `ConstraintViolationException` | drop |
| `21`, `22` (data: value too long, out of range, bad encoding) | `DataException` | drop |
| `07`, `20`, `2A`, `37`, `42`, `65`, `S0` (syntax, missing table or column) | `SQLGrammarException` | drop |
| `40001`, and the PostgreSQL codes `40P01`, `55P03`, `57014` (serialization failure, deadlock, lock not available, statement cancelled) | lock or time-out classes | see the lock quirk below |
| MySQL errors 1205 (lock wait time-out) and 1317 (query interrupted), whatever the SQLSTATE | lock or time-out classes | see the lock quirk below |
| anything else, or no SQLSTATE (for example MySQL error 1366, a character that the column cannot store; PostgreSQL `53300` "too many connections" and `57P01` "server shutting down") | `GenericJDBCException` | retry forever |

The table applies to an error raised while the record is sent to the database. An
error raised by the begin or the commit of the transaction reaches the writer as
Hibernate's `TransactionException`, which is not in the retried class (Quirk below). *Source:
`DbQueue.processBatchOfData()`, `processSingleObject()`,
`shouldKeepTryingBecauseConnectionException()`; Hibernate 6.5.3, read from
the jar: `SQLStateConversionDelegate` (the category tables),
`PostgreSQLDialect.buildSQLExceptionConversionDelegate()`.*

> **Quirk (bug).** *Lock and time-out errors.* For these classes the persistence
> library raises a `jakarta.persistence` exception, which the writer's handlers
> do not catch, so the attempt ends as in RUN-129. If the batch transaction
> fails this way, the whole batch is lost. If an individual write fails this
> way, that record and all later records of the batch are lost. (Both cases were
> observed with SQLSTATE `40001`; the other codes were read from the library.) A
> reimplementation MUST apply RUN-131 to these errors as to any other. It SHOULD
> then retry the individual record a limited number of times before it drops the
> record, because these errors are transient.

> **Quirk (bug).** When the connection fails exactly at the begin or the
> commit of an individual record, Java drops the record whatever the SQLSTATE
> unless the keep-trying state of the Quirk above is already set for it
> (the commit case was observed with an injected error; for the begin only the
> exception class was). A reimplementation SHOULD treat such an error by its
> SQLSTATE, as in the table.

> **Quirk.** Because unclassifiable errors are in the retry-forever class, a
> record that always fails with such an error blocks its queue permanently
> (other queues are unaffected) until the queue fills and drops data. A
> reimplementation SHOULD retry forever only for errors positively identified
> as connectivity failures (for PostgreSQL, SQLSTATE class 08 and network
> errors) and SHOULD cap retries for anything else.
>
> **Unverified** — The table above was read from the library. On PostgreSQL a
> duplicate key and a too-long value were observed to be dropped, and an
> administrator shutdown and a refused connection to be retried; other errors
> and MySQL were not provoked (Open question 3).

**[RUN-133]** (Core) Connection loss. When the root cause of a batch failure
is a socket timeout, a socket error, or an SQL error whose message contains
`statement closed`, the writer MUST log, with the e-mail marker,
`Had a connection problem to the database. Likely means that the db was
rebooted or that the connection to it was lost. Therefore creating a new
SessionFactory so get new connections.`, discard all connection pools
(RUN-102) and obtain a new pool for its agency, and then retry the batch
individually (RUN-132). *Source: `DbQueue.processBatchOfData()`.*

> **Quirk (bug).** If the database is still unreachable at that moment, creating
> the new pool fails, the error ends the batch attempt (RUN-129), and the whole
> batch is lost: up to `transitclock.db.batchSize` records per queue (observed).
> A reimplementation MUST keep the batch and retry it once the database is
> reachable.

**[RUN-135]** (Core) Ordering. Within one queue, records are committed in the
order they were added, across batches and through individual retries, because
each queue has a single writer. There is **no** ordering between queues and
no transaction spans two record types: a reader of the database may see a
match or prediction before the vehicle location it was derived from, and
after a crash may find one without the other. *Source: `DbQueue` (one writer
per queue).*

**[RUN-137]** (Core) Durability. Queued records exist only in memory. Records
not yet committed when the process stops are lost; there is no flush
operation and no shutdown flush (RUN-076). Tests and tools that need to know
the data has been written poll the database or the queue size (RUN-140).
*Source: `DataDbLogger`, `DbQueue` (no flush or stop methods).*

**[RUN-140]** (Extended) The pipeline reports a queue size and a fill level
for monitoring. Both are those of the **`Prediction` queue only**, chosen
because it is normally the largest. They are used by the database-queue
monitor (`transitclock.monitoring.maxQueueFraction`,
`14-operations-and-tooling.md`) and by the playback modules, which wait for
the size to reach zero before finishing. *Source:
`DataDbLogger.queueLevel()`, `queueSize()`.*

> **Quirk.** A backlog in any other queue is invisible to the monitor, and
> playback may finish before the other queues are empty. A reimplementation
> SHOULD report the maximum over all queues.

**[RUN-141]** (Extended) Each queue has a second thread that wakes every 60
seconds of host-clock time and, if the writer drained at least one record
since the last report, logs at info level
`wrote <count> <label> messages in <s>s, (<rate>/s) ` and resets the count.
*Source: `DbQueue.ThroughputMonitor` (`run()`, `processThroughput()`).*

> **Quirk.** `<s>` is computed as elapsed seconds ÷ 1000 (so it prints 0) and
> `<rate>` by integer division. The line is diagnostic; a reimplementation MAY
> omit it or print correct values.

### 3.10 Logging

Log output is not an interface that other programs consume, so most of it is
not specified. The parts below are relied on by operators and by the
documentation.

**[RUN-160]** (Extended) Log events are routed by the name of the component
that emits them (Java logger name = class name) into named streams. With the
bundled `logback.xml`, Core writes these streams:

| Stream (file base name) | Component name prefix | Content |
|---|---|---|
| `core` | everything not listed below (root) | general operation; also copied to standard output |
| `configParams` | `org.transitclock.config` | one line per resolved parameter (RUN-026) and configuration errors |
| `avl` | `org.transitclock.avl` | AVL feed modules: every vehicle location read |
| `match` | `org.transitclock.db.structs.Match` | every match created |
| `matcher` | `org.transitclock.core.TemporalMatcher`, `…core.SpatialMatcher` (also copied to `core`) | matching diagnostics |
| `arrivalDeparture` | `org.transitclock.db.structs.ArrivalDeparture`; `…core.ArrivalDepartureGeneratorDefaultImpl` (also copied to `core`) | every arrival and departure created |
| `prediction` | `org.transitclock.core.PredictionGeneratorDefaultImpl`, `…core.predictiongenerator`, `…core.TravelTimeDetails`, `…core.DwellTimeDetails` | predictions generated |
| `schedBasedPreds` | `org.transitclock.core.schedBasedPreds` | schedule-based prediction module |
| `vehicleEvents` | `org.transitclock.db.structs.VehicleEvent` | every vehicle event created |
| `frequency` | `org.transitclock.core.VehicleState` | vehicle state diagnostics |
| `cache` | `org.transitclock.core.dataCache` (debug level) | historical cache activity. The file also has two entries for the cache library, but they name `net.sf.ehcache`, the package of an older major version of that library; the version in use logs under `org.ehcache`, which matches neither, so the library's own output goes to `core` |
| `holding` | `org.transitclock.core.holdingmethod.HoldingTimeGeneratorDefaultImpl` (debug level) | holding time generation |
| `predAccuracy` | `org.transitclock.core.predAccuracy.PredictionAccuracyModule` | prediction accuracy sampling |
| `externalPredAccuracy` | `org.transitclock.core.predAccuracy.gtfsrt.GTFSRealtimePredictionAccuracyModule` | external prediction accuracy sampling |
| `monitoring` | `org.transitclock.monitoring` | monitors |
| `autoAssigner` | `org.transitclock.core.autoAssigner` | automatic block assignment |
| `mapmatch` | `org.transitclock.custom.barefoot.BarefootAVLModule` | map matching (Legacy) |
| `sql` | SQL statements of the persistence library (disabled by default) | — |

A reimplementation SHOULD keep the stream names `core`, `configParams`,
`avl`, `match`, `arrivalDeparture`, `prediction` and `monitoring`, which the
operator documentation refers to. The root level is info. The bundled file
sets **debug** for the `cache`, `holding`, `predAccuracy`,
`externalPredAccuracy` and `mapmatch` components, for
`…core.ArrivalDepartureGeneratorDefaultImpl` and for
`…core.dataCache.jcs.DwellTimeModelCache` (which it sends to `prediction`),
and **warn** for `…core.TravelTimeDetails` and `…core.DwellTimeDetails`, so
the info lines of those two never reach `prediction`. *Source:
`transitclock/src/main/resources/logback.xml` (`<logger>` elements);
`core/dataCache/ehcache/CacheManagerFactory.java` (imports `org.ehcache.*`).*

**[RUN-161]** (Extended) With the bundled `logback.xml`, each stream is
written to `<logDir>/<agencyId>/core/<yyyy>/<MM>/<dd>/<stream>.log`, where
`<logDir>` is the property `transitclock.logging.dir` (default `/Logs`),
`<agencyId>` is `transitclock.core.agencyId` (default `DEFAULT`) and the date
is the current date in the zone that was the process default when logging was
initialized: in Core that is the host's zone, not the agency's (observed). At the first event
after midnight a new day's file is started and the previous day's file is
compressed to `<stream>.log.gz`. At most 3 days and 1 GB are kept per
stream, except `configParams`, which has no limit. Timestamps inside the files that
have them use the zone named by the property `logback.timezone`.
*Source: `logback.xml`.*

> **Quirk.** In the bundled `logback.xml` the default for `logback.timezone`
> is `Europe/Dublin`, and the `core` stream pattern is the bare message with
> no timestamp, level or component. The alternative files listed below default
> to `America/Los_Angeles` and include time, level, thread and source
> location. Neither default is the agency's zone.

The repository ships alternative logging configurations selected with the
logging library's own property `logback.configurationFile`:
`logbackDefault.xml`, `logbackWithPredictions.xml`, `logbackDebugMatching.xml`
(same streams as above with debug detail for matching and SQL),
`logbackPlayback.xml` (directory `…/<agencyId>/playback/`, every line tagged
`PLAYBACK`), `logbackGtfs.xml` and `logbackGtfsWithSql.xml` (GTFS import,
directory `…/gtfsConfig/`), `logbackUpdateGtfsSchedule.xml`
(`…/updateSchedule/`) and `logbackUpdateTravelTimes.xml`
(`…/updateTravelTimes/`). The REST and web tiers have their own
`logbackTomcat.xml`.

**[RUN-162]** (Extended) The e-mail marker. Selected error events carry a
marker named `EMAIL` meaning "notify an operator". A reimplementation MUST
keep these events distinguishable from ordinary errors (for example a
structured-log attribute `alert=true`) so that a deployment can route them.
What happens to them is a matter of logging configuration:

- with the bundled `logback.xml` there is no mail appender, so marked events
  are written to their normal stream and nothing is sent;
- `logbackDefault.xml`, `logbackWithPredictions.xml` and
  `logbackDebugMatching.xml` *configure* a mail appender: each marked event
  at info level or above is to send one e-mail, synchronously (the logging
  thread waits), to the address in property `logback.errorEmail`, through
  the SMTP server `logback.smtpHost` port 465 with TLS and credentials
  `logback.smtpUsername` / `logback.smtpPassword`, from
  `errorLogger@transitclock.org`, with subject
  `<LEVEL> <ComponentName> - <message>`, and including up to 2 preceding
  events sent to that appender for context (its buffer of 3 includes the
  triggering event; in `logbackDebugMatching.xml` the buffer is 1, so there is
  no preceding event).

*Source: `logging/Markers.java`; `logback.xml`; `logbackDefault.xml`.*

> **Quirk — no shipped logging configuration sends mail.** The mail appender
> of those three files belongs to the logging library version in the build
> (logback 1.3.14), which is compiled against the `javax.mail` API, while the
> project declares only the `jakarta.mail` API and its implementation. The
> bundled `logback.xml` records the result in a comment where its own mail
> appender used to be: instantiation fails with a missing-class error, which
> removes the appender, and any root logger that references it, at startup.
> The three alternative files still declare the appender and attach it to
> the root logger, so they are stale in this respect. The e-mail marker is
> therefore, in the current system, only a tag on the log line.
> *Source: `transitclock/pom.xml` (logback 1.3.14; `jakarta.mail-api`,
> `angus-mail`); the comment before the `CONFIG` appender in `logback.xml`;
> `logbackDefault.xml` (`ERROR_SMTP`).*
>
> With each of the three files the mail appender was observed to fail to load,
> leaving the root logger with no appender.

**[RUN-163]** (Extended) The events that carry the e-mail marker are, by
component:

| Component | Condition | Specified in |
|---|---|---|
| Parameter resolution | parameter with no default has no valid value | RUN-025 |
| Write pipeline | queue level rises or falls across a threshold; database connection lost | RUN-126, RUN-127, RUN-133 |
| Named threads / modules | a worker thread ends with an unexpected error | RUN-083 |
| Timeout handler | error in the timeout scan | `06-matching.md` |
| AVL executor, AVL client, polling AVL modules, JMS client, AmigoCloud module | queue rejection or unexpected processing/feed errors | `05-avl-ingestion.md` |
| AVL processor | improper assignment grab (when `transitclock.core.emailMessagesWhenAssignmentGrabImproper`) | `06-matching.md` |
| Arrival/departure generation | an arrival/departure time too far from the AVL time (`transitclock.arrivalsDepartures.allowableDifferenceBetweenAvlTimeSecs`) | `07-arrivals-departures-headways-holding.md` |
| Arrival/departure record | trip short name requested outside a Core process | `01-domain-model-and-schema.md` |
| Block loading | lazy load of a block's trips fails for a reason other than a lost connection | `01-domain-model-and-schema.md` |
| Bounded executor | a worker task ends with an unexpected error or out of memory | `03-utilities.md` |
| Schedule-based predictions module | unexpected error in a pass | `08-prediction-generation.md` |
| Service-interface servers | construction or registration failures, and the later "resolved" notice | `10-service-interfaces.md` |
| Monitoring module, e-mail sender, archive module, GTFS-updated module | their own failures | `14-operations-and-tooling.md` |

*Source: all uses of `Markers.email()` in `transitclock/src/main/java`.*

## 4. Configuration

### 4.1 How to read the catalogue

**[RUN-190]** (Core) A reimplementation MUST accept, for every feature it
implements, the property names of section 4.5 exactly as written —
including misspellings (`biasabjuster`, `maxdaystoseach`,
`maxSceheduleAdherence`, `secondsBetweenMonitorinPolling`,
`blockLoading.agressive`), inconsistent capitalization
(`transitclock.travelTimes.*` versus `transitclock.traveltimes.*`) and the
odd prefixes of the last group — with the same type, default and unit, so
that existing configuration files keep their meaning. The default is not
carried over for the five account parameters marked *(omitted)*, which have
none, nor for `transitclock.db.encryptionPassword`, which has to be set
(DATA-242). *Source: every `new …ConfigValue(` expression in the repository.*

The catalogue has one row per property name, or one row per distinct default
where a name is declared more than once (RUN-027): 344 rows for 338 names and
376 declarations.

- **Type** is the declared type (RUN-022).
- **Default** is the coded default. Where the code computes it, the value is
  given first and the code expression follows in parentheses. `null` is an
  explicit null default; *none* means declared without a default (RUN-025).
  For five account parameters the coded default is omitted here, and a
  reimplementation MUST NOT give them one.
- **Unit** is taken from the parameter name, its coded description and its
  default expression. "—" means dimensionless or not applicable.
- **Declared in** is the declaring class, as a path relative to
  `src/main/java/org/transitclock/` in module `transitclock` unless prefixed
  with another module's name.
- **Effect** is a one-line index entry based on the coded description, which
  in this code base is sometimes stale. The owning section is authoritative
  for behavior; where this author found the description and the code to
  disagree, the entry says so. An entry never decides which side a value
  exactly equal to a limit falls on; the owning requirement does.
- **Tier** is the tier of the requirement in the owning section that defines
  what the parameter does. Two kinds of parameter are Extended (or Legacy)
  although a Core requirement names them, because a Core-only
  reimplementation hard-wires the default and never reads them: parameters
  that select an implementation by Java class name
  (`transitclock.core.predictionGeneratorClass`,
  `…arrivalDepartureGeneratorClass`, `…headwayGeneratorClass`,
  `…holdingTimeGeneratorClass`, `transitclock.core.cache.dwellTimeModelCache`,
  `transitclock.core.cache.stopArrivalDepartureCache`),
  and switches whose default leaves an Extended feature off
  (`transitclock.core.pauseIfDbQueueFilling`,
  `transitclock.autoBlockAssigner.ignoreAvlAssignments`,
  `transitclock.schedBasedPreds.cancelTripOnTimeout` and
  `…afterStartTimeMinutes`). A parameter that this section merely uses as an
  example keeps the tier of its owning section. Where an owning section
  assigns a different tier to the behavior, that section prevails.

The 24 parameters declared without a default (RUN-025) are:
`transitclock.avl.authenticationPassword`,
`transitclock.avl.authenticationUser`,
`transitclock.avl.georgiaTechFeedDomainName`,
`transitclock.avl.georgiaTechFeedPort`,
`transitclock.avl.mbtaCommuterRailFeedUrl`,
`transitclock.avl.nextbus.agencyNameForFeed`, `transitclock.avl.url`,
`transitclock.avl.validationQuery`, `transitclock.avl.vta.url`,
`transitclock.avl.workwaveApiKey`, `transitclock.avl.zonarAccount`,
`transitclock.avl.zonarPassword`, `transitclock.avl.zonarUserName`,
`transitclock.core.timezone`,
`transitclock.custom.lametro.agencyNameForLametroRailFeed`,
`transitclock.gtfs.dirName`, `transitclock.gtfs.stopCodeBaseValue`,
`transitclock.gtfs.url`, `transitclock.gtfs.validBlockIds`,
`transitclock.maintenance.awsVaultName`,
`transitclock.maintenance.logDirForInventoryFile`,
`transitclock.maintenance.logFileBaseDir`,
`transitclock.maintenance.logFileSubDir`,
`transitclock.monitoring.emailRecipients`.

### 4.2 Properties read directly from the property store

These are not typed parameters: they have no declaration, no default handling
and are not logged at startup. They can be set on the command line or, like
any property, in a configuration file.

| Property | Read by | Effect | Tier |
|---|---|---|---|
| `transitclock.configFiles` | configuration loader | `;`-separated list of configuration files (RUN-002). Must be set on the command line. | Core |
| `transitclock.logging.dir` | logging configuration | Root directory of log files; default `/Logs` (RUN-161). | Extended |
| `logback.timezone` | logging configuration | Zone of timestamps in log lines (RUN-161). | Extended |
| `logback.configurationFile` | logging library | Selects a logging configuration file other than the bundled `logback.xml`. | Extended |
| `logback.errorEmail`, `logback.smtpHost`, `logback.smtpUsername`, `logback.smtpPassword` | alternative logging configurations | Recipient and SMTP server for e-mail-marked events (RUN-162). | Extended |
| `hibernate.connection.url` | connection pool | Complete connection URL, replacing the one built by RUN-103. Normally set in the database configuration file, which wins; as a property it is used when the file does not set it (RUN-103). | Core |
| `hibernate.ro.connection.url` | connection pool | Complete connection URL of the read-only pool (RUN-105). Same sources as the row above. | Extended |
| `transitclock.core.integrationTest` | `avl/BatchCsvAvlFeedModule`, `applications/GtfsFileProcessor` | If set to any value, those components do not terminate the process when finished; they set `transitclock.core.csvImported` / `transitclock.core.gtfsImported` to `true` in the property store instead (AVL-117, GTFS-009). | Core (AVL-117); Legacy (GTFS-009) |
| `transitclock.enableSystemMonitoring` | `monitoring/AgencyMonitor` | `true` (any case) adds the memory, CPU, disk-space and database monitors. | Extended |
| `transitclock.environmentName`, `transitclock.cloudwatch.awsAccessKey`, `transitclock.cloudwatch.awsSecretKey`, `transitclock.cloudwatch.awsEndpoint` | `monitoring/CloudwatchService` | AWS CloudWatch metric publishing (OPS-027 to OPS-030). | Extended |
| `transitclock.apikey` | web UI templates | API key the web UI uses to call the REST tier. | Extended |

### 4.3 Database configuration file

The settings below are not parameters of this system; they are the contents
of the shipped database configuration files, listed so that a reimplementation
can choose equivalent pool settings.

| Setting | `docs/examples/postgres_hibernate.cfg.xml` (production sample) | `hsql_hibernate.cfg.xml` (bundled default) | Pipeline/integration test files |
|---|---|---|---|
| Driver / dialect | PostgreSQL | HSQLDB | HSQLDB |
| Connection URL | not set (built by RUN-103) | `jdbc:hsqldb:hsql://localhost/test` | `jdbc:hsqldb:mem:xdb` in the pipeline file, `jdbc:hsqldb:mem://localhost/xdb` in the integration file (read-only URL the same in each) |
| User / password | not set (RUN-104) | `sa` / empty | `SA` / empty |
| Pool: minimum / maximum connections | 2 / 20 written; 1 / 20 in effect (note below) | library default (pool settings commented out) | library default |
| Pool: idle connection timeout | 300 s written; not in effect | — | — |
| Pool: cached prepared statements | 50 written; not in effect | — | — |
| Statements per JDBC batch | 100 | 1 | 1 |
| Order inserts / updates for batching | true / true | true / true | true / true |
| Batch fetch size (lazy loading) | 100 | 100 | 100 |
| Autocommit | true | true | true |
| Schema mode | `update` (add missing tables and columns at pool creation) | `update` | `update` |
| SQL echo / formatting | off | on | formatting on |
| Named queries | `named_queries.hbm.xml` | `named_queries.hbm.xml` | `named_queries.hbm.xml` |

The pool settings of the production sample are `hibernate.c3p0.*` properties, but
the build does not contain the c3p0 integration. Hibernate logs that it ignores
them and uses its built-in pool of 1 to 20 connections (observed).

The production sample notes that the JDBC batch size should evenly divide
`transitclock.db.batchSize`.

### 4.4 File-system locations used at run time

| Location | Set by | Default |
|---|---|---|
| Process-ID file | `transitclock.core.pidDirectory` (RUN-051) | `/usr/local/transitclock/<agencyId>.pid` |
| Log directory | `transitclock.logging.dir` (RUN-161) | `/Logs/<agencyId>/core/yyyy/MM/dd/` |
| Historical cache persistence | bundled `ehcache.xml` (not a parameter) | `/usr/local/transitclock/cache/` |
| E-mail settings file | `transitclock.utils.emailConfigFile` | `/usr/local/transitclock/config/emailconfig.properties` |
| Database configuration file | `transitclock.hibernate.configFile` (RUN-100) | bundled `hsql_hibernate.cfg.xml` |

### 4.5 Parameter catalogue

#### `transitclock.api.*` (4 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.api.apiKeyLastUpdateLimitSec` | int | `3` | s | `db/webstructs/ApiKeyManager` | Minimum time between re-reads of the API-key cache from the database when an unknown key is presented. | Core |
| `transitclock.api.gtfsRtCacheSeconds` | int | `15` (`DEFAULT_MAX_GTFS_RT_CACHE_SECS`) | s | `transitclockApi: api/rootResources/GtfsRealtimeApi` | How long the REST tier reuses a generated GTFS-realtime feed message before rebuilding it. | Core |
| `transitclock.api.includeTripUpdateDelay` | boolean | `false` | — | `transitclockApi: api/gtfsRealtime/GtfsRtTripFeed` | When true, the GTFS-realtime TripUpdate carries a trip-level `delay` field. | Core |
| `transitclock.api.predictionMaxFutureSecs` | int | `3600` (`60 * 60`) | s | `transitclockApi: api/gtfsRealtime/GtfsRtTripFeed` | Predictions further in the future than this are left out of the GTFS-realtime TripUpdates feed. | Core |

#### `transitclock.arrivalsDepartures.*` (3 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.arrivalsDepartures.allowableDifferenceBetweenAvlTimeSecs` | int | `86400` (`1 * Time.SEC_PER_DAY`) | s | `core/ArrivalDepartureGeneratorDefaultImpl` | An arrival/departure whose time differs from the AVL report time by this much or more is treated as an error and logged (ARRDEP-097). | Core |
| `transitclock.arrivalsDepartures.maxStopsBetweenMatches` | int | `12` | stops | `core/ArrivalDepartureGeneratorDefaultImpl` | More stop paths than this between two consecutive matches suppresses arrival/departure generation for the pair (ARRDEP-024). | Core |
| `transitclock.arrivalsDepartures.maxStopsWhenNoPreviousMatch` | int | `1` | stops | `core/ArrivalDepartureGeneratorDefaultImpl` | Back-fill on a first match happens only when the match is on the block's first trip at a stop path index strictly between 0 and this value; the default 1 disables it (ARRDEP-071). | Core |

#### `transitclock.autoBlockAssigner.*` (6 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.autoBlockAssigner.allowableEarlySeconds` | int | `180` (`3*Time.SEC_PER_MIN`) | s | `core/autoAssigner/AutoBlockAssigner` | How early a vehicle may be and still be automatically assigned to a block. | Extended |
| `transitclock.autoBlockAssigner.allowableLateSeconds` | int | `300` (`5*Time.SEC_PER_MIN`) | s | `core/autoAssigner/AutoBlockAssigner` | How late a vehicle may be and still be automatically assigned to a block. | Extended |
| `transitclock.autoBlockAssigner.autoAssignerEnabled` | boolean | `false` | — | `core/autoAssigner/AutoBlockAssigner` | Enables automatic assignment of unassigned vehicles to active blocks. | Extended |
| `transitclock.autoBlockAssigner.ignoreAvlAssignments` | boolean | `false` | — | `core/autoAssigner/AutoBlockAssigner` | When true, assignments in the AVL feed are ignored so every vehicle must be auto-assigned (testing aid). | Extended |
| `transitclock.autoBlockAssigner.minDistanceFromCurrentReport` | double | `100.0` | m | `core/autoAssigner/AutoBlockAssigner` | The earlier of the two AVL reports the auto-assigner compares must be more than this far from the current one, to be sure the vehicle is moving. | Extended |
| `transitclock.autoBlockAssigner.minTimeBetweenAutoAssigningSecs` | int | `30` | s | `core/autoAssigner/AutoBlockAssigner` | Minimum interval per vehicle between auto-assignment attempts. | Extended |

#### `transitclock.avl.*` (85 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.avl.alternativemaxspeed` | double | `15.0` | m/s | `configData/AvlConfig` | Registered, but nothing in the Java reads it (see `05-avl-ingestion.md` section 4). | Extended |
| `transitclock.avl.amigocloud.apiToken` | string | *(omitted)* | — | `avl/AmigoCloudAvlModule` | AmigoCloud API token. | Legacy |
| `transitclock.avl.amigocloud.datasetId` | long | `12556` | — | `avl/AmigoCloudAvlModule` | AmigoCloud dataset identifier of the AVL feed. | Legacy |
| `transitclock.avl.amigocloud.projectId` | long | `661` | — | `avl/AmigoCloudAvlModule` | AmigoCloud project identifier of the AVL feed. | Legacy |
| `transitclock.avl.amigocloud.userId` | long | `1194` | — | `avl/AmigoCloudAvlModule` | AmigoCloud user identifier of the AVL feed. | Legacy |
| `transitclock.avl.authenticationPassword` | string | *none* | — | `avl/PollUrlAvlModule` | HTTP basic-authentication password for polled AVL feeds; unset means no authentication. | Core |
| `transitclock.avl.authenticationUser` | string | *none* | — | `avl/PollUrlAvlModule` | HTTP basic-authentication user for polled AVL feeds; unset means no authentication. | Core |
| `transitclock.avl.barefoot.port` | int | `1235` | TCP port | `custom/traccar/TraccarBarefootAVLModule` | Port of the Barefoot map-matching server that the Traccar-Barefoot module sends samples to. | Legacy |
| `transitclock.avl.barefoot.server` | string | `"127.0.0.1"` | host | `custom/traccar/TraccarBarefootAVLModule` | Host of the Barefoot map-matching server that the Traccar-Barefoot module sends samples to. | Legacy |
| `transitclock.avl.barefoot.subscribe.minprobability` | double | `0.1` | probability 0–1 | `custom/barefoot/BarefootAVLModule` | Barefoot map-match candidates are used only when their probability is strictly above this (AVL-188). | Legacy |
| `transitclock.avl.barefoot.subscribe.port` | int | `1235` | TCP port | `custom/barefoot/BarefootAVLModule` | Port of the Barefoot server the Barefoot AVL module subscribes to. | Legacy |
| `transitclock.avl.barefoot.subscribe.server` | string | `"127.0.0.1"` | host | `custom/barefoot/BarefootAVLModule` | Host of the Barefoot server the Barefoot AVL module subscribes to. | Legacy |
| `transitclock.avl.bullrunner.playbackEndTime` | string | `"08-09-2018 23:00:00"` | date-time `MM-dd-yyyy HH:mm:ss` | `custom/bullrunner/BullrunnerPlaybackModule` | Registered but never read; no effect. The playback has no end. | Legacy |
| `transitclock.avl.bullrunner.playbackStartTime` | string | `"08-06-2018 12:00:00"` | date-time `MM-dd-yyyy HH:mm:ss` | `custom/bullrunner/BullrunnerPlaybackModule` | Start of the Bullrunner historical playback window. | Legacy |
| `transitclock.avl.bullrunnerbasePlaybackUrl` | string | `"http://transit.jadorno.com/bullrunner/gtfsrt/vehicle_positions"` | URL | `custom/bullrunner/BullrunnerPlaybackModule` | URL of the Bullrunner historical vehicle-positions feed. | Legacy |
| `transitclock.avl.calAmpFeedPort` | int | `20500` | UDP port | `avl/calAmp/CalAmpAvlModule` | UDP port on which CalAmp GPS tracker messages are received. | Extended |
| `transitclock.avl.csvAvlFeedFileName` | string | `"/Users/Mike/cvsAvlData/testAvlData.csv"` | file path | `avl/BatchCsvAvlFeedModule`; `avl/via/BatchCsvAvlFeedModule` | CSV file of AVL reports read by the batch CSV AVL modules. The default is a developer's local path. | Core |
| `transitclock.avl.csvFileOutputDir` | string | `"/Users/Mike/gtfsRealtimeData/csv"` | directory | `applications/ConvertGtfsRtToCsvFile` | Output directory of the GTFS-realtime-to-CSV conversion tool. | Extended |
| `transitclock.avl.dbQuery` | string | `"select ID as Id, BusID as busId,  CAST(CONCAT(RptDate, ' ', RptTime) AS DATETIME) AS rptDateTime, LatDD as lat, LonDD as lon, LogonRoute as logonRoute, LogonTrip as logonTrip, RptDate as reportDate from tblbuses;"` | SQL | `custom/DbAvlReader` | Query the database-polling AVL reader runs to fetch vehicle locations. | Legacy |
| `transitclock.avl.dbUrl` | string | null | JDBC URL | `custom/DbAvlReader` | JDBC URL of the external AVL database polled by the database AVL reader. | Legacy |
| `transitclock.avl.feedPollingRateSecs` | int | `5` | s | `configData/AvlConfig` | Interval between polls of a polled AVL feed. | Core |
| `transitclock.avl.feedTimeoutInMSecs` | int | `10000` | ms | `configData/AvlConfig` | Connect/read timeout of one AVL feed request. | Extended |
| `transitclock.avl.feedUrl` | string | `"https://api-v3.mbta.com/vehicles/?filter%5Bid%5D=y1696,y1708,y1709,y1710,y1717,y1718&sort=-updated_at"` | URL | `custom/mbta/HighFreqAvlModule` | URL of the MBTA v3 vehicles JSON feed used by the high-frequency MBTA module. | Legacy |
| `transitclock.avl.filterVehicleIdList` | string | null | — | `custom/aws/AvlSqsClientModule` | Vehicle IDs the SQS AVL client restricts processing to; unset means all. | Legacy |
| `transitclock.avl.georgiaTechFeedDomainName` | string | *none* | host | `custom/georgiaTech/GeorgiaTechAvlModule` | Host of the Georgia Tech AVL socket feed. | Legacy |
| `transitclock.avl.georgiaTechFeedPort` | int | *none* | TCP port | `custom/georgiaTech/GeorgiaTechAvlModule` | Port of the Georgia Tech AVL socket feed. | Legacy |
| `transitclock.avl.gtfsRealtimeFeedURI` | string | `"file:///C:/Users/Mike/gtfsRealtimeData"` | URI | `avl/GtfsRealtimeModule` | Location of the GTFS-realtime VehiclePositions feed polled by `GtfsRealtimeModule`. The default is a developer's local path, so the parameter is in practice required. | Core |
| `transitclock.avl.gtfsRealtimeFeedURI` | string | `"http://developer.onebusaway.org/wmata-gtfsr/vehiclePositions"` | URI | `custom/irishrail/GtfsRtAvlModule` | Same property name, declared again by the Irish Rail module with a different default. | Legacy |
| `transitclock.avl.gtfsRealtimeFeedURIs` | string list | null | list of URIs | `applications/ConvertGtfsRtToCsvFile`; `avl/BatchGtfsRealtimeModule` | GTFS-realtime files or URLs read by the batch GTFS-realtime module and the CSV conversion tool. | Extended |
| `transitclock.avl.jmsNumThreads` | int | `1` | threads | `avl/AvlJmsClientModule`; `custom/DbAvlReader`; `custom/aws/AvlSqsClientModule` | Number of threads consuming AVL reports from the JMS queue (also read by the SQS and database AVL readers). | Extended |
| `transitclock.avl.jmsQueueSize` | int | `350` | reports | `avl/AvlJmsClientModule`; `custom/DbAvlReader`; `custom/aws/AvlSqsClientModule` | Limit on AVL reports waiting for or being processed by the threads behind the JMS reader (also used by the SQS and database readers; AVL-142). | Extended |
| `transitclock.avl.maxLatitude` | float | `55.0` | degrees | `configData/AvlConfig` | AVL reports north of this latitude are rejected. | Core |
| `transitclock.avl.maxLongitude` | float | `-60.0` | degrees | `configData/AvlConfig` | AVL reports east of this longitude are rejected. | Core |
| `transitclock.avl.maxSpeed` | double | `31.3` | m/s | `configData/AvlConfig` | An AVL report whose own speed field is above this is rejected (AVL-040; 31.3 m/s is 70 mph). The matcher also uses it (`06-matching.md`). | Core |
| `transitclock.avl.maxStopPathsAhead` | int | `999` | stop paths | `configData/AvlConfig` | How many stop paths ahead of the previous match the spatial matcher may look. | Core |
| `transitclock.avl.mbtaBusLocFeedUrl` | string | `"https://s3.amazonaws.com/mbta-busloc-s3/VehiclePositions_enhanced.json"` | URL | `custom/mbta/BusLocAvlModule` | URL of the MBTA BusLoc JSON feed. | Legacy |
| `transitclock.avl.mbtaCommuterRailFeedUrl` | string | *none* | URL | `custom/mbta/KeolisAvlModule`; `custom/mbta/MbtaCommuterRailAvlModule` | URL of the MBTA commuter-rail (Keolis) feed. Declared by two modules. | Legacy |
| `transitclock.avl.messageLogFrequency` | int | `10000` (`DEFAULT_MESSAGE_LOG_FREQUENCY`) | messages | `custom/aws/AvlSqsClientModule` | The SQS AVL client logs a progress line every this many messages. | Legacy |
| `transitclock.avl.minLatitude` | float | `15.0` | degrees | `configData/AvlConfig` | AVL reports south of this latitude are rejected. | Core |
| `transitclock.avl.minLongitude` | float | `-135.0` | degrees | `configData/AvlConfig` | AVL reports west of this longitude are rejected. | Core |
| `transitclock.avl.minSpeedForValidHeading` | double | `1.5` | m/s | `configData/AvlConfig` | Below this reported speed the heading of an AVL report is treated as unknown. | Core |
| `transitclock.avl.minTimeBetweenAvlReportsSecs` | int | `5` | s | `configData/AvlConfig` | A report whose GPS time is less than this many whole seconds after the vehicle's last processed report is not processed; it only replaces the vehicle's current report and refreshes the vehicle cache (AVL-038). | Core |
| `transitclock.avl.nextbus.agencyNameForFeed` | string | *none* | — | `avl/NextBusAvlModule` | Agency name used in NextBus feed requests; unset means use the agency ID. | Extended |
| `transitclock.avl.nextbus.apiClockSkewMsecs` | int | `0` | ms | `avl/NextBusAvlModule` | Correction subtracted when deriving GPS time from the NextBus `secsSinceReport` attribute. | Extended |
| `transitclock.avl.nextbus.url` | string | `"http://webservices.nextbus.com/service/publicXMLFeed"` | URL | `avl/NextBusAvlModule` | URL of the NextBus public XML feed. | Extended |
| `transitclock.avl.nextbus.useTripShortNameForAssignment` | boolean | `false` | — | `avl/NextBusAvlModule` | Use the trip short name instead of the block from the NextBus feed as the vehicle assignment. | Extended |
| `transitclock.avl.numThreads` | int | `1` | threads | `avl/AvlExecutor` | Number of worker threads that process AVL reports. | Core |
| `transitclock.avl.offsetForMapOfChina` | boolean | `false` | — | `applications/ConvertGtfsRtToCsvFile` | Apply the China map coordinate offset to positions written by the CSV conversion tool. | Legacy |
| `transitclock.avl.playbackEndTime` | string | `""` | date-time `MM-dd-yyyy HH:mm:ss` | `avl/PlaybackModule` | End of the database AVL playback window; empty means continue up to the present. | Core |
| `transitclock.avl.playbackRealtime` | boolean | `false` | — | `avl/PlaybackModule` | Replay AVL at the original pace instead of as fast as possible. | Core |
| `transitclock.avl.playbackSkipIntervalMinutes` | int | `120` | min | `avl/PlaybackModule` | During real-time playback, a gap in the data of this length or longer is skipped; a shorter one is waited out (`05-avl-ingestion.md`). | Core |
| `transitclock.avl.playbackStartDelayMinutes` | int | `3` | min | `avl/PlaybackModule` | Delay before playback starts (time to attach a debugger). | Core |
| `transitclock.avl.playbackStartTime` | string | `""` | date-time `MM-dd-yyyy HH:mm:ss` | `avl/PlaybackModule` | Start of the database AVL playback window. | Core |
| `transitclock.avl.playbackVehicleId` | string | `""` | — | `avl/PlaybackModule` | Restrict playback to one vehicle; empty means all vehicles. | Core |
| `transitclock.avl.pollingRateMsec` | int | `30000` | ms | `custom/DbAvlReader` | Polling interval of the database AVL reader. | Legacy |
| `transitclock.avl.processInRealTime` | boolean | `false` | — | `avl/BatchCsvAvlFeedModule`; `avl/via/BatchCsvAvlFeedModule`; `custom/gtt/GTTCsvAvlModule` | Batch CSV AVL modules sleep between reports to reproduce the original timing instead of running flat out. | Core |
| `transitclock.avl.queueSize` | int | `2000` | reports | `avl/AvlExecutor` | Capacity of the queue between AVL feed modules and the AVL-processing threads. | Core |
| `transitclock.avl.shouldLogToStdOut` | boolean | `false` | — | `configData/AvlConfig` | Print every AVL report to standard error (debugging). | Extended |
| `transitclock.avl.shouldProcessAvl` | boolean | `true` | — | `avl/PollUrlAvlModule` | When false, polled AVL reports are read and logged but not processed. | Core |
| `transitclock.avl.shouldUseJms` | boolean | `false` | — | `configData/AvlConfig` | Route AVL reports through a JMS queue instead of processing them in the reading process. | Core |
| `transitclock.avl.snsArn` | string | null | — | `custom/aws/AvlSqsClientModule` | AWS SNS topic the SQS AVL client republishes to. | Legacy |
| `transitclock.avl.snsKey` | string | null | — | `custom/aws/AvlSqsClientModule` | AWS access key for SNS publishing. | Legacy |
| `transitclock.avl.snsSecret` | string | null | — | `custom/aws/AvlSqsClientModule` | AWS secret key for SNS publishing. | Legacy |
| `transitclock.avl.sqsKey` | string | null | — | `custom/aws/AvlSqsClientModule` | AWS access key for reading the SQS AVL queue. | Legacy |
| `transitclock.avl.sqsSecret` | string | null | — | `custom/aws/AvlSqsClientModule` | AWS secret key for reading the SQS AVL queue. | Legacy |
| `transitclock.avl.sqsUrl` | string | null | URL | `custom/aws/AvlSqsClientModule` | URL of the AWS SQS queue that carries AVL messages. | Legacy |
| `transitclock.avl.testroute` | string | null | route ID | `custom/bullrunner/BullrunnerPlaybackModule`; `custom/mbta/HighFreqAvlModule` | Route used by experimental MBTA and Bullrunner modules. Declared three times with defaults null, `"77"` and null. | Legacy |
| `transitclock.avl.testroute` | string | `"77"` | route ID | `custom/mbta/BusLocAvlModule` | Route used by experimental MBTA and Bullrunner modules. Declared three times with defaults null, `"77"` and null. | Legacy |
| `transitclock.avl.timeZoneStr` | string | `""` | tz database name | `applications/ConvertGtfsRtToCsvFile` | Time zone used by the GTFS-realtime-to-CSV conversion tool. | Extended |
| `transitclock.avl.traccar.baseurl` | string | `"http://127.0.0.1:8082/api"` | URL | `custom/traccar/TraccarAVLModule` | Base URL of the Traccar server API. | Extended |
| `transitclock.avl.traccar.email` | string | `"admin"` | — | `custom/traccar/TraccarAVLModule` | User name for the Traccar server API. | Extended |
| `transitclock.avl.traccar.password` | string | `"admin"` | — | `custom/traccar/TraccarAVLModule` | Password for the Traccar server API. | Extended |
| `transitclock.avl.traccar.source` | string | `"Traccar"` | — | `custom/traccar/TraccarAVLModule` | Value stored in the `source` field of AVL reports created from Traccar. | Extended |
| `transitclock.avl.transloc.agencyId` | string | `"255"` | — | `avl/TranslocAvlModule` | TransLoc agency identifier. | Legacy |
| `transitclock.avl.transloc.apiKey` | string | *(omitted)* | — | `avl/TranslocAvlModule` | TransLoc API key. | Legacy |
| `transitclock.avl.transloc.url` | string | `"https://transloc-api-1-2.p.mashape.com/"` | URL | `avl/TranslocAvlModule` | Base URL of the TransLoc API. | Legacy |
| `transitclock.avl.unmarshaller` | class | `WmataAvlTypeUnmarshaller.class` | Java class name | `custom/aws/AvlSqsClientModule` | Class that converts SQS messages to AVL reports. | Legacy |
| `transitclock.avl.unpredictableAssignmentsRegEx` | string | `""` | regular expression | `configData/AvlConfig` | Assignments matching this pattern (training, out of service) are never made predictable; empty disables the filter. | Core |
| `transitclock.avl.url` | string | *none* | URL | `avl/PollUrlAvlModule` | URL polled by the generic polling AVL modules. Subclasses such as `GtfsRealtimeModule` define their own URL parameter. | Core |
| `transitclock.avl.validationQuery` | string | *none* | SQL | `custom/DbAvlReader` | Connection validation query of the database AVL reader's pool. Declared with two arguments, so the intended default `select 1` is taken as the description and the parameter has no default. | Legacy |
| `transitclock.avl.vta.url` | string | *none* | URL | `custom/vta/VtaAcsAvlModule` | URL of the VTA ACS AVL feed. | Legacy |
| `transitclock.avl.workwaveApiKey` | string | *none* | — | `avl/WorkwaveAvlModule` | API key for the Workwave AVL feed. | Legacy |
| `transitclock.avl.zonarAccount` | string | *none* | — | `avl/ZonarAvlModule` | Zonar account name (part of the request host name). | Legacy |
| `transitclock.avl.zonarPassword` | string | *none* | — | `avl/ZonarAvlModule` | Zonar API password. | Legacy |
| `transitclock.avl.zonarUserName` | string | *none* | — | `avl/ZonarAvlModule` | Zonar API user name. | Legacy |

#### `transitclock.blockLoading.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.blockLoading.agressive` | boolean | `false` | — | `db/structs/Block` | Load every block's trips eagerly at startup instead of lazily on first use. | Core |

#### `transitclock.cache.*` (3 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.cache.core.daysPopulateHistoricalCache` | int | `0` | days | `configData/CoreConfig` | Number of past days of arrivals/departures replayed into the historical caches at Core startup; 0 disables (RUN-067). | Extended |
| `transitclock.cache.memcached.host` | string | `"127.0.0.1"` | host | `core/dataCache/memcached/scheduled/DwellTimeModelCache`; `core/dataCache/memcached/scheduled/KalmanErrorCache`; `core/dataCache/memcached/scheduled/StopArrivalDepartureCache`; `core/dataCache/memcached/scheduled/TripDataHistoryCache` | Host of the memcached server used by the alternative memcached cache implementations. Declared by four classes. | Legacy |
| `transitclock.cache.memcached.port` | int | `11211` | TCP port | `core/dataCache/memcached/scheduled/DwellTimeModelCache`; `core/dataCache/memcached/scheduled/KalmanErrorCache`; `core/dataCache/memcached/scheduled/StopArrivalDepartureCache`; `core/dataCache/memcached/scheduled/TripDataHistoryCache` | Port of that memcached server. Declared by four classes. | Legacy |

#### `transitclock.core.*` (76 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.core.afterStopDistance` | double | `50.0` | m | `configData/CoreConfig` | A vehicle less than this far past a stop is still at the stop (MATCH-150). | Core |
| `transitclock.core.agencyId` | string | null | — | `configData/AgencyConfig` | Identifier of the agency this process serves; default database name, log directory component and service-registry name (RUN-040). | Core |
| `transitclock.core.allowableBadAssignments` | int | `0` | count | `core/AvlProcessor` | How many reports carrying an assignment that is not valid (AVL-042) a predictable vehicle may receive while keeping its current assignment; MATCH-081 gives the exact rule. | Extended |
| `transitclock.core.allowableEarlyDepartureTimeForLoggingEvent` | int | `60` | s | `configData/CoreConfig` | A terminal departure earlier than this creates a vehicle event. | Core |
| `transitclock.core.allowableEarlyForLayoverSeconds` | int | `3600` (`60 * Time.SEC_PER_MIN`) | s | `configData/CoreConfig` | How long before its start time a trip counts as currently active (MATCH-290). The name is historical; nothing layover-specific reads it. | Core |
| `transitclock.core.allowableEarlySeconds` | int | `900` (`15 * Time.SEC_PER_MIN`) | s | `configData/CoreConfig` | Early bound of `isWithinBounds` (MATCH-204). A predictable vehicle whose schedule adherence is outside the bounds is made unpredictable and matched again (MATCH-045); a temporal match outside them is rejected when the expected travel time is more than 2 minutes (MATCH-220); also an input to the end-of-block test for no-schedule blocks (ARRDEP-015). | Core |
| `transitclock.core.allowableEarlySecondsForInitialMatching` | int | `600` (`10 * Time.SEC_PER_MIN`) | s | `configData/CoreConfig` | When first matched to its block assignment a vehicle must be less than this early (MATCH-205). | Core |
| `transitclock.core.allowableEarlyTimeForEarlyDepartureSecs` | int | `300` (`5*Time.SEC_PER_MIN`) | s | `configData/CoreConfig` | A vehicle that has left a layover less than this early may be treated as an early departure rather than as moving within the layover (MATCH-223). | Core |
| `transitclock.core.allowableLateAtTerminalForLoggingEvent` | int | `60` (`1*Time.SEC_PER_MIN`) | s | `configData/CoreConfig` | A vehicle still at a terminal more than this long after its scheduled departure creates a vehicle event (MATCH-045). | Core |
| `transitclock.core.allowableLateDepartureTimeForLoggingEvent` | int | `240` (`4*Time.SEC_PER_MIN`) | s | `configData/CoreConfig` | A terminal departure later than this creates a vehicle event. | Core |
| `transitclock.core.allowableLateSeconds` | int | `5400` (`90 * Time.SEC_PER_MIN`) | s | `configData/CoreConfig` | Late bound of `isWithinBounds` (MATCH-204). A predictable vehicle whose schedule adherence is outside the bounds is made unpredictable and matched again (MATCH-045); a temporal match outside them is rejected when the expected travel time is more than 2 minutes (MATCH-220); also an input to the end-of-block test for no-schedule blocks (ARRDEP-015). | Core |
| `transitclock.core.allowableLateSecondsForInitialMatching` | int | `1200` (`20 * Time.SEC_PER_MIN`) | s | `configData/CoreConfig` | When first matched to its block assignment a vehicle must be less than this late (MATCH-205). | Core |
| `transitclock.core.allowableNumberOfBadMatches` | int | `2` | count | `configData/CoreConfig` | Number of consecutive failed spatial/temporal matches a predictable vehicle is allowed; one more makes it unpredictable (with the default, the third; MATCH-030). | Core |
| `transitclock.core.arrivalDepartureGeneratorClass` | string | `"org.transitclock.core.ArrivalDepartureGeneratorDefaultImpl"` | Java class name | `core/ArrivalDepartureGeneratorFactory` | Selects the arrival/departure generator implementation; the default names the Core implementation. | Extended |
| `transitclock.core.avlHistoryMaxSize` | int | `20` | reports | `configData/CoreConfig` | Number of AVL reports kept per vehicle. | Core |
| `transitclock.core.beforeStopDistance` | double | `50.0` | m | `configData/CoreConfig` | A vehicle with less than this distance remaining to a stop is at the stop (MATCH-150). | Core |
| `transitclock.core.blockactiveForTimeAfterSecs` | int | `-1` (`new Integer(-1)`) | s | `core/BlocksInfo` | Passed as the "allowable after" argument of the block-active test when listing currently active blocks; the default −1 is passed unchanged (meaning defined with block activity in 06-matching.md). | Extended |
| `transitclock.core.blockactiveForTimeBeforeSecs` | int | `0` (`new Integer(0)`) | s | `core/BlocksInfo` | How long before its start a block already counts as active when listing active blocks. | Extended |
| `transitclock.core.cache.dwellTimeModelCache` | string | null | Java class name | `core/dataCache/DwellTimeModelCacheFactory` | Selects the dwell-time model cache implementation; unset means no dwell model cache. | Extended |
| `transitclock.core.cache.errorCacheClass` | string | `"org.transitclock.core.dataCache.ehcache.KalmanErrorCache"` | Java class name | `core/dataCache/ErrorCacheFactory` | Selects the Kalman error cache implementation. | Extended |
| `transitclock.core.cache.stopArrivalDepartureCache` | string | `"org.transitclock.core.dataCache.ehcache.StopArrivalDepartureCache"` | Java class name | `core/dataCache/StopArrivalDepartureCacheFactory` | Selects the per-stop arrival/departure cache implementation. | Extended |
| `transitclock.core.cache.tripDataHistoryCache` | string | `"org.transitclock.core.dataCache.ehcache.frequency.TripDataHistoryCache"` | Java class name | `core/dataCache/TripDataHistoryCacheFactory` | Selects the per-trip arrival/departure history cache implementation. | Extended |
| `transitclock.core.cacheReloadEndTimeStr` | string | `""` | date-time `MM-dd-yyyy HH:mm:ss` | `applications/Core` | End of an explicit startup cache-reload window; used only when the start is also set (RUN-066). | Extended |
| `transitclock.core.cacheReloadStartTimeStr` | string | `""` | date-time `MM-dd-yyyy HH:mm:ss` | `applications/Core` | Start of an explicit startup cache-reload window; used only when the end is also set (RUN-066). | Extended |
| `transitclock.core.deadheadingShortVersusLongDistance` | float | `1000.0` | m | `configData/CoreConfig` | Distance separating "short" from "long" deadheads when estimating whether a vehicle can reach the start of a trip in time. | Core |
| `transitclock.core.defaultBreakTimeSec` | int | `0` | s | `configData/CoreConfig` | Assumed driver break at a layover stop. | Core |
| `transitclock.core.distanceBetweenAvlsForInitialMatchingWithoutHeading` | double | `100.0` | m | `configData/CoreConfig` | When a report has no heading, an earlier report more than this far from it is needed to establish direction during initial matching (MATCH-130). | Core |
| `transitclock.core.distanceFromEndOfBlockForInitialMatching` | double | `250.0` | m | `configData/CoreConfig` | Initial spatial matches closer than this to the end of the block are rejected. | Core |
| `transitclock.core.distanceFromLastStopForEndMatching` | double | `250.0` | m | `configData/CoreConfig` | Closer than this to the block's last stop, the next report may be matched to the end of the block. | Core |
| `transitclock.core.distanceFromLayoverForEarlyDeparture` | double | `180.0` | m | `configData/CoreConfig` | Distance along the path past a layover stop beyond which a vehicle is considered to have departed early. | Core |
| `transitclock.core.dwelltime.model` | string | `"org.transitclock.core.predictiongenerator.scheduled.dwell.DwellAverage"` | Java class name | `core/predictiongenerator/scheduled/dwell/DwellTimeModelFactory` | Selects the dwell-time prediction model. | Extended |
| `transitclock.core.earlyToLateRatio` | double | `3.0` | ratio | `configData/CoreConfig` | How much worse being early is than being late when schedule adherence is used to choose a temporal match. | Core |
| `transitclock.core.emailMessagesWhenAssignmentGrabImproper` | boolean | `false` | — | `core/AvlProcessor` | When a vehicle's match to a block that another vehicle holds is rejected as improper, also log an error with the e-mail marker (MATCH-061). | Legacy |
| `transitclock.core.eventHistoryMaxSize` | int | `20` | events | `configData/CoreConfig` | Declared, never read: nothing in any module calls its getter. (The coded description says "number of arrival/departure events kept per vehicle".) | Legacy |
| `transitclock.core.exclusiveBlockAssignments` | boolean | `true` | — | `configData/CoreConfig` | When a vehicle is assigned a block, other vehicles holding that block are unassigned. | Core |
| `transitclock.core.frequency.cacheIncrementsForFrequencyService` | int | `10800` (`180*60`) | s | `core/dataCache/frequency/FrequencyBasedHistoricalAverageCache` | Width of the time-of-day buckets of the frequency-based historical average cache. | Extended |
| `transitclock.core.frequency.maxDwellTimeFilterValue` | int | `600000` | ms | `core/dataCache/frequency/FrequencyBasedHistoricalAverageCache` | Dwell times at or above this are excluded from frequency-based averages. | Extended |
| `transitclock.core.frequency.maxTravelTimeFilterValue` | int | `600000` | ms | `core/dataCache/frequency/FrequencyBasedHistoricalAverageCache` | Travel times at or above this are excluded from frequency-based averages. | Extended |
| `transitclock.core.frequency.minDwellTimeFilterValue` | int | `0` | ms | `core/dataCache/frequency/FrequencyBasedHistoricalAverageCache` | Dwell times at or below this are excluded from frequency-based averages. | Extended |
| `transitclock.core.frequency.minTravelTimeFilterValue` | int | `0` | ms | `core/dataCache/frequency/FrequencyBasedHistoricalAverageCache` | Travel times at or below this are excluded from frequency-based averages. | Extended |
| `transitclock.core.generateHoldingTimeWhenPredictionWithin` | long | `0` | ms | `core/PredictionGeneratorDefaultImpl` | A prediction that is still in the future and closer to now than this triggers holding-time generation (PRED-060). | Extended |
| `transitclock.core.headwayGeneratorClass` | string | `"org.transitclock.core.HeadwayGeneratorDefaultImpl"` | Java class name | `core/HeadwayGeneratorFactory` | Selects the headway generator implementation. | Extended |
| `transitclock.core.holdingTimeGeneratorClass` | string | null | Java class name | `core/holdingmethod/HoldingTimeGeneratorFactory` | Selects the holding-time generator; unset disables holding times. | Extended |
| `transitclock.core.ignoreInactiveBlocks` | boolean | `true` | — | `core/AvlProcessor` | When matching a route assignment, a block of that route that is not active at the report's time is skipped without examining its trips (MATCH-065). It has no effect on block or trip assignments. | Extended |
| `transitclock.core.layoverDistance` | double | `2000.0` | m | `configData/CoreConfig` | Minimum radius within which a vehicle matches a layover that is not the first stop of the block (MATCH-105); also a limit in arrival/departure generation (ARRDEP-022). | Core |
| `transitclock.core.longDistanceDeadheadingSpeed` | float | `10.0` | m/s | `configData/CoreConfig` | Assumed speed for long deadheads. | Core |
| `transitclock.core.matchHistoryMaxSize` | int | `20` | matches | `configData/CoreConfig` | Number of matches kept per vehicle. | Core |
| `transitclock.core.maxDistanceForAssignmentGrab` | double | `10000.0` | m | `core/AvlProcessor` | A vehicle whose match is farther than this from its segment may not take a block from healthy vehicles (exact conditions: MATCH-060). | Core |
| `transitclock.core.maxDistanceFromSegment` | double | `60.0` | m | `configData/CoreConfig` | A spatial match must be closer than this to its path segment; a stop path or a route may override it (MATCH-104). | Core |
| `transitclock.core.maxDistanceFromSegmentForAutoAssigning` | double | `60.0` | m | `configData/CoreConfig` | The same limit (closer than this) for a spatial match made by the auto-assigner or by route-assignment matching (MATCH-104). | Core |
| `transitclock.core.maxDwellTime` | int | `600000` (`10 * Time.MS_PER_MIN`) | ms | `core/DwellTimeDetails` | Dwell times above this are ignored by caches and prediction calculations. | Extended |
| `transitclock.core.maxHeadingOffsetFromSegment` | float | `360.0` | degrees | `configData/CoreConfig` | Vehicle heading and segment heading must differ by less than this for a spatial match; 360 disables the check (MATCH-103). | Core |
| `transitclock.core.maxLateCutoffPredsForNextTripsSecs` | int | `2147483647` (`Integer.MAX_VALUE`) | s | `core/PredictionGeneratorDefaultImpl` | When a vehicle is later than this, predictions for its later trips are marked uncertain. | Core |
| `transitclock.core.maxMatchDistanceFromAVLRecord` | double | `500.0` | m | `core/AvlProcessor` | A match farther than this from the AVL position, on a trip that has already started, creates an `AVL Conflict` vehicle event (MATCH-072). | Extended |
| `transitclock.core.maxPredictionTimeForDbSecs` | int | `1800` (`30*Time.SEC_PER_MIN`) | s | `configData/CoreConfig` | Only predictions less than this far ahead are queued for database storage; 0 stores none. | Core |
| `transitclock.core.maxPredictionsTimeSecs` | int | `2700` (`45 * Time.SEC_PER_MIN`) | s | `core/PredictionGeneratorDefaultImpl` | How far into the future predictions are generated. | Core |
| `transitclock.core.maxTravelTime` | int | `1800000` (`30 * Time.MS_PER_MIN`) | ms | `core/TravelTimeDetails` | Registered but never read; no effect (`08-prediction-generation.md`, PRED-190). | Extended |
| `transitclock.core.minDistanceForDelayed` | double | `60.0` | m | `configData/CoreConfig` | A vehicle that travels less than this in `timeForDeterminingDelayedSecs` is flagged delayed. | Core |
| `transitclock.core.minDistanceForNoProgress` | double | `60.0` | m | `configData/CoreConfig` | A vehicle that travels less than this in `timeForDeterminingNoProgress` is made unpredictable. | Core |
| `transitclock.core.onlyNeedArrivalDepartures` | boolean | `false` | — | `configData/CoreConfig` | Batch speed-up: skip generating and storing predictions, headways, AVL reports and matches; keep only arrivals/departures (MATCH-003, ARRDEP-003). | Core |
| `transitclock.core.pauseIfDbQueueFilling` | boolean | `false` | — | `configData/CoreConfig` | Makes threads that enqueue database writes sleep while a write queue is more than 20 % full (RUN-128). | Extended |
| `transitclock.core.pidDirectory` | string | `"/usr/local/transitclock/"` | directory | `configData/CoreConfig` | Directory of the process-ID file written at Core startup; concatenated without a separator (RUN-051). | Extended |
| `transitclock.core.predictionGeneratorClass` | string | `"org.transitclock.core.PredictionGeneratorDefaultImpl"` | Java class name | `core/PredictionGeneratorFactory` | Selects the prediction generator implementation; the default names the Core implementation. | Extended |
| `transitclock.core.predictiongenerator.biasabjuster` | string | null | Java class name | `core/predictiongenerator/bias/BiasAdjusterFactory` | Selects a bias adjuster applied to predictions; unset means none. The misspelling is part of the name. | Extended |
| `transitclock.core.predictiongenerator.datafilter.dwelltime` | string | `"org.transitclock.core.predictiongenerator.datafilter.DwellTimeDataFilterImpl"` | Java class name | `core/predictiongenerator/datafilter/DwellTimeFilterFactory` | Selects the filter applied to dwell-time samples. | Extended |
| `transitclock.core.predictiongenerator.datafilter.traveltime` | string | `"org.transitclock.core.predictiongenerator.datafilter.TravelTimeDataFilterImpl"` | Java class name | `core/predictiongenerator/datafilter/TravelTimeFilterFactory` | Selects the filter applied to travel-time samples. | Extended |
| `transitclock.core.shortDistanceDeadheadingSpeed` | float | `4.0` | m/s | `configData/CoreConfig` | Assumed speed for short deadheads. | Core |
| `transitclock.core.spatialMatchToLayoversAllowedForAutoAssignment` | boolean | `false` | — | `core/SpatialMatcher` | Lets the auto-assigner consider spatial matches to layovers (experimental). | Extended |
| `transitclock.core.storeDwellTimeStopPathPredictions` | boolean | `false` | — | `core/PredictionGenerator` | Store per-stop dwell-time predictions for algorithm comparison (large volume); only the frequency historical-average generator writes them (PRED-083). | Extended |
| `transitclock.core.storeTravelTimeStopPathPredictions` | boolean | `false` | — | `core/PredictionGenerator` | Store every per-stop-path travel-time prediction for algorithm comparison (large volume). | Extended |
| `transitclock.core.terminalDistanceForRouteMatching` | double | `100.0` | m | `core/AvlProcessor` | A vehicle must be at least this far from a terminal before a route assignment is matched to a trip. | Extended |
| `transitclock.core.timeForDeterminingDelayedSecs` | int | `240` (`4 * Time.SEC_PER_MIN`) | s | `configData/CoreConfig` | Look-back interval for deciding that a vehicle is delayed. The coded description says "msec"; the name and default are seconds. | Core |
| `transitclock.core.timeForDeterminingNoProgress` | int | `480000` (`8 * Time.MS_PER_MIN`) | ms | `configData/CoreConfig` | Look-back interval for deciding that a vehicle is making no progress; 0 disables the check. | Core |
| `transitclock.core.timezone` | string | *none* | tz database name | `utils/TimeZoneSetter` | Process time zone applied by `TimeZoneSetter.setTimezone()`; Core does not call it (RUN-043). | Extended |
| `transitclock.core.useArrivalPredictionsForNormalStops` | boolean | `true` | — | `core/PredictionGeneratorDefaultImpl` | Publish arrival rather than departure predictions for stops that are not wait stops. | Core |
| `transitclock.core.useExactSchedTimeForWaitStops` | boolean | `true` | — | `core/PredictionGeneratorDefaultImpl` | Predict the scheduled departure time at wait stops instead of schedule time plus historic wait time. | Core |

#### `transitclock.custom.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.custom.lametro.agencyNameForLametroRailFeed` | string | *none* | — | `custom/lametro/LametroRailNextBusAvlModule` | Agency name used in the LA Metro rail NextBus feed; unset means use the agency ID. | Legacy |

#### `transitclock.db.*` (10 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.db.batchSize` | int | `100` | objects | `configData/DbSetupConfig` | Maximum number of objects written per transaction by the asynchronous write pipeline (RUN-130). | Core |
| `transitclock.db.dbHost` | string | null | host[:port] | `configData/DbSetupConfig` | Database host used when the connection URL is built (RUN-103). | Core |
| `transitclock.db.dbName` | string | null | — | `configData/DbSetupConfig` | Database name; unset means the agency ID (RUN-101). | Core |
| `transitclock.db.dbPassword` | string | null | — | `configData/DbSetupConfig` | Database password; overrides the database configuration file. Never logged. | Core |
| `transitclock.db.dbType` | string | `"mysql"` | JDBC subprotocol | `configData/DbSetupConfig` | Database type used when the connection URL is built: `mysql`, `postgresql` (RUN-103). | Core |
| `transitclock.db.dbUserName` | string | null | — | `configData/DbSetupConfig` | Database user; overrides the database configuration file. | Core |
| `transitclock.db.encryptionPassword` | string | a placeholder | — | `utils/Encryption` | Key for encrypting agency database passwords stored in the web-agency registry. The default is a placeholder and must be changed. | Core |
| `transitclock.db.socketTimeoutSec` | int | `0` | s | `configData/DbSetupConfig` | Connect and socket timeout added to a built connection URL; 0 adds none (RUN-103). | Core |
| `transitclock.db.storeDataInDatabase` | boolean | `true` | — | `configData/CoreConfig` | When false, the asynchronous write pipeline discards everything handed to it (RUN-123). | Core |
| `transitclock.db.validateQuery` | string | `"SELECT 1"` | SQL | `gtfs/DbConfig` | Query run every 60 s on the long-lived configuration session to detect a dead connection. | Core |

#### `transitclock.gtfs.*` (18 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.gtfs.agencyId` | string | `"missionBay"` | — | `custom/missionBay/GtfsFromNextBus` | Agency name written to GTFS files generated from NextBus. | Legacy |
| `transitclock.gtfs.blockIdRegEx` | string | null | regular expression | `gtfs/gtfsStructs/GtfsTrip` | First capture group replaces the GTFS block ID at import. | Extended |
| `transitclock.gtfs.capitalize` | boolean | `false` | — | `gtfs/TitleFormatter` | Re-capitalize names and headsigns at GTFS import. | Extended |
| `transitclock.gtfs.dirName` | string | *none* | directory | `gtfs/GtfsUpdatedModule` | Where the GTFS-updated module stores a downloaded GTFS file. | Extended |
| `transitclock.gtfs.gtfsDirectory` | string | `"C:/GTFS/"` | directory | `custom/missionBay/GtfsFromNextBus` | Output directory of GTFS files generated from NextBus. | Legacy |
| `transitclock.gtfs.gtfsRouteType` | string | `"3"` | GTFS route_type | `custom/missionBay/GtfsFromNextBus` | Route type written to GTFS files generated from NextBus. | Legacy |
| `transitclock.gtfs.intervalMsec` | long | `14400000` (`4 * Time.MS_PER_HOUR`) | ms | `gtfs/GtfsUpdatedModule` | How often the GTFS-updated module checks the GTFS URL for a change. | Extended |
| `transitclock.gtfs.minDistanceBetweenStopsToDisambiguateHeadsigns` | double | `1000.0` | m | `gtfs/GtfsData` | Trips sharing a headsign are disambiguated by last-stop name only when their last stops are **more than** this far apart (strictly greater; `04-gtfs-import.md`, GTFS-190). | Core |
| `transitclock.gtfs.nextBusAgencyId` | string | `"sf-mission-bay"` | — | `custom/missionBay/GtfsFromNextBus` | NextBus agency name used when generating GTFS from NextBus. | Legacy |
| `transitclock.gtfs.nextbusFeedUrl` | string | `"http://webservices.nextbus.com/service/publicXMLFeed"` | URL | `custom/missionBay/GtfsFromNextBus` | NextBus feed URL used when generating GTFS from NextBus. | Legacy |
| `transitclock.gtfs.outputPathsAndStopsForGraphingRouteIds` | string | null | comma-separated route IDs | `gtfs/GtfsData` | Routes whose paths and stops are dumped for plotting during GTFS import. | Extended |
| `transitclock.gtfs.routeIdFilterRegEx` | string | null | regular expression | `gtfs/GtfsData` | Only routes whose `route_id` matches are imported and processed; unset means all. | Extended |
| `transitclock.gtfs.serviceId` | string | `"wkd"` | — | `custom/missionBay/GtfsFromNextBus` | Service ID written to GTFS files generated from NextBus. | Legacy |
| `transitclock.gtfs.stopCodeBaseValue` | int | *none* | integer | `gtfs/GtfsData` | When a stop has no stop code and its ID is numeric, stop code = stop ID + this value. No default: unset is null, which logs an e-mail-marked error at every GTFS import (RUN-025). | Core |
| `transitclock.gtfs.tripIdFilterRegEx` | string | null | regular expression | `gtfs/GtfsData` | Only trips whose `trip_id` matches are imported; unset means all. | Extended |
| `transitclock.gtfs.tripShortNameRegEx` | string | null | regular expression | `gtfs/gtfsStructs/GtfsTrip` | First capture group applied to the trip ID supplies a missing trip short name. | Core |
| `transitclock.gtfs.url` | string | *none* | URL | `gtfs/GtfsUpdatedModule` | Location of the GTFS zip file watched by the GTFS-updated module. | Extended |
| `transitclock.gtfs.validBlockIds` | string list | *none* | list | `custom/missionBay/GtfsFromNextBus` | Block IDs accepted when generating GTFS from NextBus. | Legacy |

#### `transitclock.gtt.*` (2 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.gtt.csvfolder` | string | `"/data"` | directory | `custom/gtt/GTTCsvAvlModule` | Folder of archived GTT AVL CSV files. | Legacy |
| `transitclock.gtt.vehiclesonredroute` | string list | null | list of vehicle IDs | `custom/gtt/GTTAvlModule` | Vehicles on the GTT "red route" holding-time trial. | Legacy |

#### `transitclock.hibernate.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.hibernate.configFile` | string | `"hsql_hibernate.cfg.xml"` | file path or resource name | `configData/DbSetupConfig` | Database configuration file (dialect, driver, pool, schema mode); looked up on the file system, then among bundled resources (RUN-100). The default is the only such file bundled with Core and points at a local HSQLDB server. | Core |

#### `transitclock.holding.*` (7 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.holding.controlStops` | string list | null | list of stop IDs | `core/holdingmethod/HoldingTimeGeneratorDefaultImpl`; `core/holdingmethod/SimpleHoldingTimeGeneratorImpl` | Stops at which holding times are generated. Declared by two generators. | Extended |
| `transitclock.holding.maxPredictionsForHoldingTimeCalculation` | int | `3` | predictions | `core/holdingmethod/HoldingTimeGeneratorDefaultImpl` | Maximum number of arrival predictions used in one holding-time calculation. | Extended |
| `transitclock.holding.plannedHeadwayMsec` | int | `540000` (`60*1000*9`) | ms | `core/holdingmethod/HoldingTimeGeneratorDefaultImpl`; `core/holdingmethod/SimpleHoldingTimeGeneratorImpl` | Planned headway used by the holding-time generators. Declared by two generators. | Extended |
| `transitclock.holding.regenerateondeparture` | boolean | `false` | — | `core/holdingmethod/HoldingTimeGeneratorDefaultImpl` | Recalculate holding times for vehicles at a control stop when another vehicle departs it. | Extended |
| `transitclock.holding.storeHoldingTimes` | boolean | `true` | — | `core/holdingmethod/HoldingTimeGeneratorDefaultImpl`; `core/holdingmethod/SimpleHoldingTimeGeneratorImpl` | Queue generated holding times for database storage. Declared by two generators. | Extended |
| `transitclock.holding.usearrivalevents` | boolean | `true` | — | `core/holdingmethod/HoldingTimeGeneratorDefaultImpl` | Generate a holding time when an arrival event occurs. | Extended |
| `transitclock.holding.usearrivalpredictions` | boolean | `true` | — | `core/holdingmethod/HoldingTimeGeneratorDefaultImpl` | Generate a holding time from arrival predictions. | Extended |

#### `transitclock.ipc.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.ipc.jmsServerURL` | string | `"jnp://localhost:1099"` | URL | `ipc/jms/JMSWrapper` | Broker URL for the JMS AVL transport. | Extended |

#### `transitclock.maintenance.*` (10 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.maintenance.awsRegion` | string | `"us-west-2"` (`AwsGlacier.OREGON_REGION`) | AWS region | `maintenance/ArchiveOldFilesModule` | Region of the AWS Glacier vault used to archive old log files. | Extended |
| `transitclock.maintenance.awsVaultName` | string | *none* | — | `maintenance/ArchiveOldFilesModule` | Glacier vault for archived log files. | Extended |
| `transitclock.maintenance.awsVaultName2` | string | null | — | `maintenance/ArchiveOldFilesModule` | Optional second Glacier vault; unset means only one archive. | Extended |
| `transitclock.maintenance.daysTillFilesArchived` | int | `90` | days | `maintenance/ArchiveOldFilesModule` | Age at which log files are archived to the first vault. | Extended |
| `transitclock.maintenance.daysTillFilesArchived2` | int | `90` | days | `maintenance/ArchiveOldFilesModule` | Age at which log files are archived to the second vault. | Extended |
| `transitclock.maintenance.logDirForInventoryFile` | string | *none* | directory | `maintenance/ArchiveOldFilesModule` | Where the archive inventory file is written. | Extended |
| `transitclock.maintenance.logFileBaseDir` | string | *none* | directory | `maintenance/ArchiveOldFilesModule` | Root of the log directory tree; not included in archived file names. | Extended |
| `transitclock.maintenance.logFileSubDir` | string | *none* | directory | `maintenance/ArchiveOldFilesModule` | Subdirectory below the base directory whose files are archived to the first vault. | Extended |
| `transitclock.maintenance.logFileSubDir2` | string | null | directory | `maintenance/ArchiveOldFilesModule` | Subdirectory archived to the second vault; unset means none. | Extended |
| `transitclock.maintenance.timeToArchive` | string | `"01:00:00"` | time of day `HH:MM:SS` | `maintenance/ArchiveOldFilesModule` | Local time of day at which the archive job runs. | Extended |

#### `transitclock.mbta.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.mbta.keolisFeedAvlTimeOffset` | int | `5` | hours | `custom/mbta/KeolisAvlModule` | Hour offset applied to GPS times in the Keolis feed. | Legacy |

#### `transitclock.modules.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.modules.optionalModulesList` | string list | empty list (`optionalModulesDefaultList`) | list of module names | `configData/CoreConfig` | Modules started by Core at startup, separated by `;` (RUN-084). | Core |

#### `transitclock.monitoring.*` (16 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.monitoring.allowableNoAvlSecs` | int | `300` (`5 * Time.SEC_PER_MIN`) | s | `monitoring/AvlFeedMonitor` | The AVL-feed monitor triggers when the last valid AVL report is more than this old (OPS-016). | Extended |
| `transitclock.monitoring.availableFreePhysicalMemoryThreshold` | long | `10485760` (`10 * 1024 * 1024L`) | bytes | `monitoring/SystemMemoryMonitor` | The memory monitor triggers below this much free physical memory. | Extended |
| `transitclock.monitoring.availableFreePhysicalMemoryThresholdGap` | long | `157286400` (`150 * 1024 * 1024L`) | bytes | `monitoring/SystemMemoryMonitor` | Hysteresis: the memory monitor clears at or above threshold + gap. | Extended |
| `transitclock.monitoring.avlFeedEmailRecipients` | string | `"monitoring@transitclock.org"` | comma-separated e-mail addresses | `monitoring/AvlFeedMonitor` | Recipients of AVL-feed monitor state changes. | Extended |
| `transitclock.monitoring.cpuThreshold` | double | `0.99` | fraction 0–1 | `monitoring/SystemCpuMonitor` | The CPU monitor triggers at or above this load. | Extended |
| `transitclock.monitoring.cpuThresholdGap` | double | `0.1` | fraction | `monitoring/SystemCpuMonitor` | Hysteresis: the CPU monitor clears only below threshold − gap. | Extended |
| `transitclock.monitoring.emailRecipients` | string | *none* | comma-separated e-mail addresses | `monitoring/MonitorBase` | Recipients of monitor state changes. No default: unset is null and logs an e-mail-marked error at class load (RUN-025). | Extended |
| `transitclock.monitoring.maxQueueFraction` | double | `0.4` | fraction 0–1 | `monitoring/DatabaseQueueMonitor` | The database-queue monitor triggers when the write queue is fuller than this (RUN-140). | Extended |
| `transitclock.monitoring.maxQueueFractionGap` | double | `0.1` | fraction | `monitoring/DatabaseQueueMonitor` | Hysteresis: the database-queue monitor clears at or below threshold − gap. | Extended |
| `transitclock.monitoring.minPredictableBlocks` | double | `0.5` | fraction 0–1 | `monitoring/PredictabilityMonitor` | Triggers when (vehicles assigned to active blocks, or `minimumPredictableVehicles` if that is more) ÷ (active blocks) is below this (OPS-019). | Extended |
| `transitclock.monitoring.minPredictableBlocksGap` | double | `0.25` | fraction | `monitoring/PredictabilityMonitor` | Hysteresis: the predictability monitor clears at or above threshold + gap. | Extended |
| `transitclock.monitoring.minimumPredictableVehicles` | int | `3` | vehicles | `monitoring/PredictabilityMonitor` | Floor applied to the predictable-vehicle count before the fraction is computed, so small fleets do not trigger. | Extended |
| `transitclock.monitoring.retryTimeoutSecs` | int | `5` | s | `monitoring/MonitorBase` | A triggered monitor is re-checked after this delay before being reported; 0 disables the re-check. | Extended |
| `transitclock.monitoring.secondsBetweenMonitorinPolling` | int | `120` | s | `monitoring/MonitoringModule` | Interval between monitoring passes. The misspelling is part of the name. | Extended |
| `transitclock.monitoring.usableDiskSpaceThreshold` | long | `1073741824` (`1024 * 1024 * 1024L`) | bytes | `monitoring/SystemDiskSpaceMonitor` | The disk-space monitor triggers below this much usable space. | Extended |
| `transitclock.monitoring.usableDiskSpaceThresholdGap` | long | `104857600` (`100 * 1024 * 1024L`) | bytes | `monitoring/SystemDiskSpaceMonitor` | Hysteresis: the disk-space monitor clears at or above threshold + gap. | Extended |

#### `transitclock.predAccuracy.*` (13 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.predAccuracy.RtTranslator` | class | null | Java class name | `core/predAccuracy/gtfsrt/GTFSRealtimePredictionAccuracyModule` | Optional class that translates stop IDs of an external GTFS-realtime feed for prediction-accuracy comparison. | Extended |
| `transitclock.predAccuracy.apiKey` | string | *(omitted)* | — | `custom/mbta/MbtaPredictionAccuracyModule` | API key for the MBTA prediction feed. | Legacy |
| `transitclock.predAccuracy.externalPredictionApiUrl` | string | `"http://webservices.nextbus.com/service/publicXMLFeed?"` | URL | `core/predAccuracy/NextBusPredictionAccuracyModule` | NextBus prediction API used for external prediction-accuracy comparison. | Legacy |
| `transitclock.predAccuracy.externalPredictionApiUrl` | string | `"http://realtime.mbta.com/developer/api/v2/predictionsbyroute?"` | URL | `custom/mbta/MbtaPredictionAccuracyModule` | Same property name, declared again by the MBTA module with a different default. | Legacy |
| `transitclock.predAccuracy.gtfsTripUpdateUrl` | string | `"http://127.0.0.1:8091/trip-updates"` | URL | `core/predAccuracy/gtfsrt/GTFSRealtimePredictionAccuracyModule` | GTFS-realtime TripUpdates feed sampled by the external prediction-accuracy module. | Extended |
| `transitclock.predAccuracy.maxEarlynessComparedToPredictionMsec` | int | `900000` (`15 * Time.MS_PER_MIN`) | ms | `core/predAccuracy/PredictionAccuracyModule` | How much earlier than predicted an arrival/departure may be and still be paired with the prediction. | Extended |
| `transitclock.predAccuracy.maxLatenessComparedToPredictionMsec` | int | `1500000` (`25 * Time.MS_PER_MIN`) | ms | `core/predAccuracy/PredictionAccuracyModule` | How much later than predicted an arrival/departure may be and still be paired with the prediction. | Extended |
| `transitclock.predAccuracy.maxPredStalenessMinutes` | int | `15` | min | `core/predAccuracy/PredictionAccuracyModule` | Unmatched predictions more than this far in the past are dropped from memory (TT-178). | Extended |
| `transitclock.predAccuracy.maxPredTimeMinutes` | int | `15` | min | `core/predAccuracy/PredictionAccuracyModule` | Only predictions up to this far ahead are sampled for accuracy analysis. | Extended |
| `transitclock.predAccuracy.maxRandomStopSelectionsPerTrip` | int | `100` | attempts | `core/predAccuracy/PredictionAccuracyModule` | Maximum random draws used to pick the sampled stops of a trip pattern. | Extended |
| `transitclock.predAccuracy.nextBusAgencyIdForApi` | string | null | — | `core/predAccuracy/NextBusPredictionAccuracyModule` | Agency name for the NextBus prediction API. | Legacy |
| `transitclock.predAccuracy.pollingRateMsec` | int | `240000` (`4 * Time.MS_PER_MIN`) | ms | `core/predAccuracy/PredictionAccuracyModule` | Interval between prediction-accuracy sampling passes. | Extended |
| `transitclock.predAccuracy.stopsPerTrip` | int | `5` | stops | `core/predAccuracy/PredictionAccuracyModule` | Number of stops sampled per trip pattern in each pass. | Extended |

#### `transitclock.prediction.*` (32 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.prediction.closestvehiclestopsahead` | int | `2` (`new Integer(2)`) | stops | `core/PredictionGenerator` | Registered; read only by code that nothing calls (PRED-270). | Legacy |
| `transitclock.prediction.data.average.mindays` | int | `1` (`new Integer(1)`) | observations | `core/predictiongenerator/frequency/traveltime/average/HistoricalAveragePredictionGeneratorImpl`; `core/predictiongenerator/scheduled/average/HistoricalAveragePredictionGeneratorImpl` | Minimum number of samples in a historical average (a count of observations, not of days, despite the name) before the historical-average generators use it in place of the default prediction (PRED-210). Declared by the frequency and schedule variants. | Extended |
| `transitclock.prediction.data.kalman.initialerrorvalue` | double | `100.0` (`new Double(100)`) | — | `core/predictiongenerator/frequency/traveltime/kalman/KalmanPredictionGeneratorImpl`; `core/predictiongenerator/scheduled/traveltime/kalman/KalmanPredictionGeneratorImpl` | Initial error covariance of the Kalman filter. Declared by the frequency and schedule variants. | Extended |
| `transitclock.prediction.data.kalman.maxdays` | int | `3` (`new Integer(3)`) | days | `core/predictiongenerator/frequency/traveltime/kalman/KalmanPredictionGeneratorImpl`; `core/predictiongenerator/scheduled/traveltime/kalman/KalmanPredictionGeneratorImpl` | Maximum days of history used in one Kalman prediction. Declared by the frequency and schedule variants. | Extended |
| `transitclock.prediction.data.kalman.maxdaystoseach` | int | `30` (`new Integer(30)`) | days | `core/predictiongenerator/frequency/traveltime/kalman/KalmanPredictionGeneratorImpl` | How far back the frequency-based Kalman generator searches for history. | Extended |
| `transitclock.prediction.data.kalman.maxdaystoseach` | int | `21` (`new Integer(21)`) | days | `core/predictiongenerator/scheduled/traveltime/kalman/KalmanPredictionGeneratorImpl` | Same property name, declared by the schedule-based Kalman generator with a different default. | Extended |
| `transitclock.prediction.data.kalman.mindays` | int | `3` (`new Integer(3)`) | days | `core/predictiongenerator/frequency/traveltime/kalman/KalmanPredictionGeneratorImpl`; `core/predictiongenerator/scheduled/traveltime/kalman/KalmanPredictionGeneratorImpl` | Minimum days of history before the Kalman generators replace the default prediction. Declared by the frequency and schedule variants. | Extended |
| `transitclock.prediction.data.kalman.percentagePredictionMethodDifferencene` | int | `50` (`new Integer(50)`) | percent | `core/predictiongenerator/frequency/traveltime/kalman/KalmanPredictionGeneratorImpl`; `core/predictiongenerator/scheduled/traveltime/kalman/KalmanPredictionGeneratorImpl` | A Kalman result differing from the fallback travel time by more than this percentage writes a `Prediction variation` record: a prediction event in the scheduled variant, and only if the millisecond threshold of the next row is also exceeded (PRED-233); a vehicle event in the frequency variant (PRED-235). Declared twice; the misspelling is part of the name. | Extended |
| `transitclock.prediction.data.kalman.tresholdForDifferenceEventLog` | int | `60000` (`new Integer(60000)`) | ms | `core/predictiongenerator/scheduled/traveltime/kalman/KalmanPredictionGeneratorImpl` | The absolute difference must exceed this before the percentage test above is applied (schedule-based variant only; PRED-233). | Extended |
| `transitclock.prediction.data.kalman.usekalmanforpartialstoppaths` | boolean | `true` (`new Boolean(true)`) | — | `core/predictiongenerator/frequency/traveltime/kalman/KalmanPredictionGeneratorImpl`; `core/predictiongenerator/scheduled/traveltime/kalman/KalmanPredictionGeneratorImpl` | Use the Kalman estimate for the partly travelled stop path the vehicle is on. Declared by the frequency and schedule variants. | Extended |
| `transitclock.prediction.dwell.average.fractionlimit` | double | `0.7` | fraction | `core/predictiongenerator/scheduled/dwell/DwellAverage` | Outlier limit of the filtered mean used by the dwell-average model (PRED-170). | Extended |
| `transitclock.prediction.dwell.average.samplesize` | int | `5` | samples | `core/predictiongenerator/scheduled/dwell/DwellAverage` | Number of samples the dwell-average model keeps. | Extended |
| `transitclock.prediction.dwell.maxDwellTimeAllowedInModel` | long | `120000` (`(long) (2 * Time.MS_PER_MIN)`) | ms | `core/dataCache/ehcache/scheduled/DwellTimeModelCache`; `core/predictiongenerator/datafilter/DwellTimeDataFilterImpl` | Dwell samples of this length or longer are rejected. Declared by the Ehcache dwell cache and the dwell-time filter. | Extended |
| `transitclock.prediction.dwell.maxHeadwayAllowedInModel` | long | `3600000` (`1*Time.MS_PER_HOUR`) | ms | `core/dataCache/ehcache/scheduled/DwellTimeModelCache`; `core/dataCache/memcached/scheduled/DwellTimeModelCache` | Headway samples of this length or longer are rejected. Declared by the Ehcache and memcached dwell caches. | Extended |
| `transitclock.prediction.dwell.maxSceheduleAdherence` | int | `600` (`(int) (10 * Time.SEC_PER_MIN)`) | s | `core/dataCache/ehcache/scheduled/DwellTimeModelCache`; `core/predictiongenerator/datafilter/DwellTimeDataFilterImpl` | Samples from vehicles later than this are rejected by the dwell model. Declared twice; the misspelling is part of the name. | Extended |
| `transitclock.prediction.dwell.minDwellTimeAllowedInModel` | long | `1000` (`(long) 1000`) | ms | `core/dataCache/ehcache/scheduled/DwellTimeModelCache` | Dwell samples of this length or shorter are rejected by the Ehcache dwell cache. | Extended |
| `transitclock.prediction.dwell.minDwellTimeAllowedInModel` | long | `0` (`(long) 0`) | ms | `core/predictiongenerator/datafilter/DwellTimeDataFilterImpl` | Same property name, declared by the dwell-time filter with a different default; the bound is exclusive there too, so a dwell of 0 ms is rejected. | Extended |
| `transitclock.prediction.dwell.minHeadwayAllowedInModel` | long | `1000` (`(long) 1000`) | ms | `core/dataCache/ehcache/scheduled/DwellTimeModelCache`; `core/dataCache/memcached/scheduled/DwellTimeModelCache` | Headway samples of this length or shorter are rejected. Declared by the Ehcache and memcached dwell caches. | Extended |
| `transitclock.prediction.dwell.minSceheduleAdherence` | int | `600` (`(int) (10 * Time.SEC_PER_MIN)`) | s | `core/dataCache/ehcache/scheduled/DwellTimeModelCache`; `core/predictiongenerator/datafilter/DwellTimeDataFilterImpl` | Samples from vehicles earlier than this are rejected by the dwell model. Declared twice. | Extended |
| `transitclock.prediction.kalman.useaverage` | boolean | `true` (`new Boolean(true)`) | — | `core/predictiongenerator/kalman/KalmanPrediction` | When true, the historical term of the Kalman filter is the mean of the history; when false it is the last element of the history array (PRED-230; which day that is differs between the scheduled and frequency generators, PRED-235). | Extended |
| `transitclock.prediction.returnArrivalPredictionForEndOfTrip` | boolean | `false` | — | `core/dataCache/PredictionDataCache` | When false, groups of predictions that are all end-of-trip arrivals are left out of a stop query that also has other predictions (PRED-120). | Core |
| `transitclock.prediction.rls.lambda` | double | `0.75` | fraction 0–1 | `core/dataCache/jcs/scheduled/DwellTimeModelCache`; `core/predictiongenerator/scheduled/dwell/DwellRLS` | Forgetting factor of the RLS dwell model; 0 forgets fastest. Declared by the RLS model and the JCS dwell cache. | Extended |
| `transitclock.prediction.rls.maxDwellTimeAllowedInModel` | long | `120000` (`(long) (2 * Time.MS_PER_MIN)`) | ms | `core/dataCache/jcs/scheduled/DwellTimeModelCache` | Dwell samples of this length or longer are rejected by the JCS scheduled dwell cache. | Legacy |
| `transitclock.prediction.rls.maxHeadwayAllowedInModel` | long | `3600000` (`1*Time.MS_PER_HOUR`) | ms | `core/dataCache/jcs/scheduled/DwellTimeModelCache` | Headway samples of this length or longer are rejected by the JCS scheduled dwell cache. | Legacy |
| `transitclock.prediction.rls.maxSceheduleAdherence` | int | `600` (`(int) (10 * Time.SEC_PER_MIN)`) | s | `core/dataCache/jcs/scheduled/DwellTimeModelCache` | Samples from vehicles later than this are rejected by the JCS scheduled dwell cache. | Legacy |
| `transitclock.prediction.rls.minDwellTimeAllowedInModel` | long | `1000` (`(long) 1000`) | ms | `core/dataCache/jcs/scheduled/DwellTimeModelCache` | Dwell samples of this length or shorter are rejected by the JCS scheduled dwell cache. | Legacy |
| `transitclock.prediction.rls.minHeadwayAllowedInModel` | long | `1000` (`(long) 1000`) | ms | `core/dataCache/jcs/scheduled/DwellTimeModelCache` | Headway samples of this length or shorter are rejected by the JCS scheduled dwell cache. | Legacy |
| `transitclock.prediction.rls.minSceheduleAdherence` | int | `600` (`(int) (10 * Time.SEC_PER_MIN)`) | s | `core/dataCache/jcs/scheduled/DwellTimeModelCache` | Samples from vehicles earlier than this are rejected by the JCS scheduled dwell cache. | Legacy |
| `transitclock.prediction.travel.maxSceheduleAdherence` | int | `600` (`(int) (10 * Time.SEC_PER_MIN)`) | s | `core/predictiongenerator/datafilter/TravelTimeDataFilterImpl` | Travel-time samples from vehicles later than this are rejected by the travel-time filter. | Extended |
| `transitclock.prediction.travel.maxTravelTimeAllowedInModel` | long | `1200000` (`(long) (20 * Time.MS_PER_MIN)`) | ms | `core/predictiongenerator/datafilter/TravelTimeDataFilterImpl` | Travel-time samples of this length or longer are rejected by the travel-time filter. | Extended |
| `transitclock.prediction.travel.minSceheduleAdherence` | int | `600` (`(int) (10 * Time.SEC_PER_MIN)`) | s | `core/predictiongenerator/datafilter/TravelTimeDataFilterImpl` | Travel-time samples from vehicles earlier than this are rejected by the travel-time filter. | Extended |
| `transitclock.prediction.travel.minTravelTimeAllowedInModel` | long | `1000` (`(long) 1000`) | ms | `core/predictiongenerator/datafilter/TravelTimeDataFilterImpl` | Travel-time samples of this length or shorter are rejected by the travel-time filter. | Extended |

#### `transitclock.reports.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.reports.showPredictionSource` | boolean | `true` | — | `transitclockWebapp: reports/ReportsConfig` | Show the prediction-source control in the web reports. | Extended |

#### `transitclock.rmi.*` (4 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.rmi.rmiHost` | string | null | host | `configData/RmiConfig` | Host of the Core process for a client; unset means look the host up in the web-agency registry. | Core |
| `transitclock.rmi.rmiPort` | int | `2099` | TCP port | `configData/RmiConfig` | Port of the service registry that Core's service interfaces are bound in. | Core |
| `transitclock.rmi.secondaryRmiPort` | int | `2098` | TCP port | `configData/RmiConfig` | Port on which Core's service objects themselves accept calls; must differ per Core process on a host. | Core |
| `transitclock.rmi.timeoutSec` | int | `4` | s | `ipc/rmi/ClientFactory` | Timeout of one client call to Core; a failed call is retried once, so the worst case is twice this. | Extended |

#### `transitclock.schedBasedPreds.*` (5 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.schedBasedPreds.afterStartTimeMinutes` | int | `8` | min | `core/schedBasedPreds/SchedBasedPredsModule` | How long after block start creation of a schedule-based vehicle is still allowed, and after which that vehicle is canceled or removed; negative = until block end and never canceled (PRED-091, PRED-095). | Extended |
| `transitclock.schedBasedPreds.beforeStartTimeMinutes` | int | `60` | min | `core/schedBasedPreds/SchedBasedPredsModule` | How long before a block's start a schedule-based vehicle is created for it. | Extended |
| `transitclock.schedBasedPreds.cancelTripOnTimeout` | boolean | `true` | — | `core/schedBasedPreds/SchedBasedPredsModule` | On timeout, mark the schedule-based vehicle's trip cancelled instead of removing it. | Extended |
| `transitclock.schedBasedPreds.pollingRateMsec` | int | `240000` (`4 * Time.MS_PER_MIN`) | ms | `core/schedBasedPreds/SchedBasedPredsModule` | Interval between scans for blocks without a vehicle. | Extended |
| `transitclock.schedBasedPreds.processImmediatelyAtStartup` | boolean | `false` | — | `core/schedBasedPreds/SchedBasedPredsModule` | Start creating schedule-based predictions at startup instead of waiting one polling interval. | Extended |

#### `transitclock.service.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.service.minutesIntoMorningToIncludePreviousServiceIds` | int | `240` (`4*Time.HOUR_IN_MINS`) | min | `core/ServiceUtils` | Until this many minutes after midnight, the previous day's service IDs are also treated as active. | Core |

#### `transitclock.sfmta.*` (8 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.sfmta.avlReportsBatchSize` | int | `10` | reports | `custom/missionBay/SfmtaApiCaller` | AVL reports are posted to the SFMTA shuttle API in batches of this size. | Legacy |
| `transitclock.sfmta.login` | string | *(omitted)* | — | `custom/missionBay/SfmtaApiCaller` | Basic-authentication user for the SFMTA shuttle API. | Legacy |
| `transitclock.sfmta.password` | string | *(omitted)* | — | `custom/missionBay/SfmtaApiCaller` | Basic-authentication password for the SFMTA shuttle API. | Legacy |
| `transitclock.sfmta.shuttleCompanyId` | string | `"11"` | — | `custom/missionBay/SfmtaApiCaller` | `ShuttleCompanyId` sent to the SFMTA shuttle API. | Legacy |
| `transitclock.sfmta.techProviderId` | string | `"248"` | — | `custom/missionBay/SfmtaApiCaller` | `TechProviderId` sent to the SFMTA shuttle API. | Legacy |
| `transitclock.sfmta.telemetryUrl` | string | `"https://services.sfmta.com/shuttle/api/Telemetries/"` | URL | `custom/missionBay/SfmtaApiCaller` | Telemetry endpoint of the SFMTA shuttle API. | Legacy |
| `transitclock.sfmta.telemetryUrl` | string | `"https://services.sfmta.com/shuttle/api/StopEvents/"` | URL | `custom/missionBay/SfmtaApiCaller` | Stop-events endpoint of the SFMTA shuttle API. Declared under the same property name as the telemetry URL, so setting the property changes both. | Legacy |
| `transitclock.sfmta.timeout` | int | `10000` | ms | `custom/missionBay/SfmtaApiCaller` | Timeout of SFMTA shuttle API calls; 0 means no timeout. | Legacy |

#### `transitclock.timeout.*` (4 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.timeout.allowableNoAvlAfterSchedDepartSecs` | int | `360` (`6 * Time.SEC_PER_MIN`) | s | `core/TimeoutHandlerModule` | A vehicle at a wait stop is timed out once the time is later than its scheduled departure plus this value and it has also been silent for the ordinary no-report limit (MATCH-404). | Core |
| `transitclock.timeout.allowableNoAvlSecs` | int | `360` (`6*Time.SEC_PER_MIN`) | s | `core/TimeoutHandlerModule` | A vehicle not at a wait stop whose last AVL report is older than this is made unpredictable (MATCH-405); also a condition of the wait-stop rule (MATCH-404) and of the removal rule (MATCH-402). | Core |
| `transitclock.timeout.pollingRateSecs` | int | `30` | s | `core/TimeoutHandlerModule` | Interval between scans for timed-out vehicles. | Core |
| `transitclock.timeout.removeTimedOutVehiclesFromVehicleDataCache` | boolean | `false` | — | `core/TimeoutHandlerModule` | Also remove a timed-out vehicle from the vehicle cache instead of only making it unpredictable. | Core |

#### `transitclock.travelTimes.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.travelTimes.resetEarlyTerminalDepartures` | boolean | `true` | — | `core/travelTimes/TravelTimesProcessor` | In travel-time processing, replace an early terminal departure with the scheduled time. | Extended |

#### `transitclock.traveltimes.*` (5 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.traveltimes.fractionLimitForStopTimes` | double | `0.7` | fraction | `core/travelTimes/TravelTimesProcessor` | Outlier limit for stop (dwell) times in travel-time processing. | Extended |
| `transitclock.traveltimes.fractionLimitForTravelTimes` | double | `0.7` | fraction | `core/travelTimes/TravelTimesProcessor` | Outlier limit for travel times in travel-time processing. | Extended |
| `transitclock.traveltimes.maxSegmentSpeedMps` | double | `27.0` | m/s | `core/travelTimes/TravelTimesProcessor` | Upper bound on the speed implied by a travel-time segment; out-of-range travel times are adjusted to this speed. | Extended |
| `transitclock.traveltimes.maxTravelTimeSegmentLength` | double | `250.0` | m | `core/travelTimes/TravelTimesProcessor` | Maximum length of a travel-time segment: a stop path is split into `truncate(length / this + 1)` equal segments (TT-040). | Extended |
| `transitclock.traveltimes.minSegmentSpeedMps` | double | `0.0` | m/s | `core/travelTimes/TravelTimesProcessor` | Lower bound on the speed implied by a travel-time segment; out-of-range travel times are adjusted to this speed. | Extended |

#### `transitclock.tripdatacache.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.tripdatacache.tripDataCacheMaxAgeSec` | int | `1296000` (`15 * Time.SEC_PER_DAY`) | s | `core/dataCache/ehcache/frequency/TripDataHistoryCache`; `core/dataCache/ehcache/scheduled/TripDataHistoryCache` | Registered but never read, so it has no effect (its description says older arrivals/departures are dropped; they are not). Declared by the frequency and schedule variants. | Extended |

#### `transitclock.updates.*` (2 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.updates.pageDbReads` | boolean | `true` | — | `core/travelTimes/DataFetcher` | Read historical data for travel-time processing in pages. | Extended |
| `transitclock.updates.pageSize` | int | `50000` | rows | `core/travelTimes/DataFetcher` | Page size of those reads. | Extended |

#### `transitclock.usage.*` (3 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.usage.maxRequests` | int | `2000` | requests | `transitclockApi: api/utils/UsageValidator` | Declared, not used: there is no request limit (`11-rest-api.md`, API-055). | Extended |
| `transitclock.usage.maxRequestsTimeMsec` | int | `1000` | ms | `transitclockApi: api/utils/UsageValidator` | Declared, not used, as the row above. | Extended |
| `transitclock.usage.maxRmiCalls` | int | `100000` | calls | `ipc/rmi/RmiCallInvocationHandler` | Maximum number of concurrent calls into a Core process from one client process. | Extended |

#### `transitclock.utils.*` (1 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.utils.emailConfigFile` | string | `"/usr/local/transitclock/config/emailconfig.properties"` | file path | `utils/EmailSender` | Properties file holding SMTP settings for e-mails sent by monitors. | Extended |

#### `transitclock.web.*` (4 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `transitclock.web.mapTileCopyright` | string | `"OpenStreetMap"` | — | `web/WebConfigParams` | Attribution text shown on web maps. | Extended |
| `transitclock.web.mapTileUrl` | string | `"https://tile.openstreetmap.org/{z}/{x}/{y}.png"` | URL template | `web/WebConfigParams` | Tile URL template for web maps. | Extended |
| `transitclock.web.scheduleEarlyMinutes` | int | `-120` | s | `transitclockWebapp: reports/ScheduleAdherenceController` | Early limit used by the schedule-adherence report. The name says minutes; the value is in **seconds** (`13-web-ui-and-reports.md`). | Extended |
| `transitclock.web.scheduleLateMinutes` | int | `420` | s | `transitclockWebapp: reports/ScheduleAdherenceController` | Late limit used by the schedule-adherence report. The name says minutes; the value is in **seconds** (`13-web-ui-and-reports.md`). | Extended |

#### Names that do not start with `transitclock.` (13 rows)

| Property | Type | Default | Unit | Declared in | Effect | Tier |
|---|---|---|---|---|---|---|
| `org.transitclock.core.dataCache.jcs.lambda` | double | `0.75` | fraction 0–1 | `core/dataCache/jcs/frequency/DwellTimeModelCache` | Forgetting factor of the recursive-least-squares (RLS) dwell model in the JCS frequency dwell cache; 0 forgets fastest. | Legacy |
| `org.transitclock.core.dataCache.jcs.maxDwellTimeAllowedInModel` | int | `120000` (`2 * Time.MS_PER_MIN`) | ms | `core/dataCache/jcs/frequency/DwellTimeModelCache` | Dwell samples of this length or longer are not fed to the JCS frequency dwell model. | Legacy |
| `org.transitclock.core.dataCache.jcs.maxHeadwayAllowedInModel` | long | `3600000` (`1*Time.MS_PER_HOUR`) | ms | `core/dataCache/jcs/frequency/DwellTimeModelCache` | Headway samples of this length or longer are not fed to the JCS frequency dwell model. | Legacy |
| `org.transitclock.core.predictiongenerator.bias.exponential.a` | double | `0.5` | — | `core/predictiongenerator/bias/ExponentialBiasAdjuster` | Multiplier `a` in the exponential bias adjustment y = a·b^x − c (x = prediction horizon in minutes). | Extended |
| `org.transitclock.core.predictiongenerator.bias.exponential.b` | double | `1.1` | — | `core/predictiongenerator/bias/ExponentialBiasAdjuster` | Base `b` in the exponential bias adjustment y = a·b^x − c. | Extended |
| `org.transitclock.core.predictiongenerator.bias.exponential.c` | double | `-0.5` | — | `core/predictiongenerator/bias/ExponentialBiasAdjuster` | Constant `c` in the exponential bias adjustment y = a·b^x − c. | Extended |
| `org.transitclock.core.predictiongenerator.bias.exponential.updown` | int | `-1` | +1 or −1 | `core/predictiongenerator/bias/ExponentialBiasAdjuster` | Sign of the exponential bias adjustment (lengthen or shorten predictions). | Extended |
| `org.transitclock.core.predictiongenerator.bias.linear.rate` | double | `0.0006` | percent per 100 ms of horizon | `core/predictiongenerator/bias/LinearBiasAdjuster` | Rate at which the linear bias adjuster's percentage adjustment grows with prediction horizon (formula in PRED-261). | Extended |
| `org.transitclock.core.predictiongenerator.bias.linear.updown` | int | `-1` | +1 or −1 | `core/predictiongenerator/bias/LinearBiasAdjuster` | Sign of the linear bias adjustment. | Extended |
| `transitime.tripdatacache.tripDataCacheMaxAgeSec` | int | `345600` (`4 * Time.SEC_PER_DAY`) | s | `core/dataCache/ehcache/StopArrivalDepartureCache` | Registered but never read, so it has no effect (its description says older arrivals/departures are dropped; they are not). The prefix `transitime` (not `transitclock`) is part of the name. | Extended |
| `transitme.web.userPredictionLimits` | boolean | `false` (`Boolean.FALSE`) | — | `transitclockWebapp: reports/ScheduleAdherenceController` | Schedule-adherence report uses the request's early/late limits rather than the configured ones. The prefix `transitme` is part of the name. | Extended |
| `transtime.rmi.debug.rmi.server` | string | null | host | `ipc/rmi/ClientFactory` | Host that clients connect to instead of the registered one (debugging). The prefix `transtime` is part of the name. | Extended |
| `useHoldingTimeInPrediction` | boolean | `false` | — | `core/PredictionGeneratorDefaultImpl` | Add the holding time to predictions. The name has no prefix. | Extended |

## 5. Porting notes

**Property store and parameters.** Java resolves each parameter lazily, when
the class that declares it is first loaded, from the global system-property
table. In Go, build one configuration object at startup: seed a
`map[string]string` from command-line `-D`-style definitions (or an
equivalent flag), apply the files with the "set only if absent" rule
(RUN-004; within one properties file the last duplicate wins, RUN-007), then resolve every known parameter into a typed struct and pass
that struct to the components. This gives the same values as Java for every
case in section 3.2 and allows two improvements the Java design cannot make:
warn about unknown `transitclock.*` names (RUN-009), and report the
no-default error only for features in use (RUN-025). Keep the property names
and the XML naming rule byte-for-byte (RUN-190, RUN-006).

**Separator and trimming.** The Java conversions are easy to get subtly
wrong: booleans are not trimmed but numbers are; `String.split(";")` drops
trailing empty strings but keeps leading and interior ones, and Go's
`strings.Split` keeps all of them. Use the tables in AT-RUN-010 to AT-RUN-013
as the conformance target for list-valued parameters, and prefer the
"SHOULD" corrections (trim, no truncation of plain strings) elsewhere.

**Core singleton.** `Core.getInstance()` is a global service locator that is
also lazily self-creating, which is why the startup order in Java is
fragile (RUN-069). In Go, construct the objects of RUN-061 explicitly in
`main` in the order of RUN-055 and pass them as dependencies. Nothing in the
externally visible behavior depends on the singleton.

**Clock.** Model RUN-045 as an interface with `Now() time.Time` and two
implementations (wall clock, settable). Inject it everywhere "now" is needed;
do not call `time.Now()` directly in pipeline code, or playback and the
acceptance tests that set the clock will not work.

**Time zone.** See the porting note under RUN-042. Carry the agency
`*time.Location` explicitly.

**Modules.** A module is a goroutine. Provide a registry from the Java class
names of RUN-085 to constructor functions. Wrap each module's `run` in a
`recover` that implements RUN-083 (log with the alert attribute, do not
restart). Go has no catchable out-of-memory condition; the "exit on
out-of-memory" branch has no equivalent and can be dropped. Pass a
`context.Context` so that modules can stop at shutdown (an improvement over
RUN-086).

**Database access.** Hibernate sessions, the session factory and the
`hibernate.cfg.xml` file have no Go equivalent. Use `database/sql` (or a
PostgreSQL driver's native pool) with one pool per database name (RUN-102).
A reimplementation needs only these facts from the database configuration
file: driver, optional full URL, user, password, pool size limits and idle
timeout (section 4.3). It SHOULD keep `transitclock.hibernate.configFile`
readable for existing deployments, or document the replacement settings. The
long-lived session of RUN-057 exists only for Hibernate lazy loading, and
nothing depends on the sessions of RUN-052 staying open; neither is to be
reproduced as a long-lived session (the start-up connectivity check and the
cache-reload queries of RUN-052 still are needed). Load the transit
configuration eagerly or query on demand.

**Write pipeline.** A queue is a buffered channel of capacity 500 000 with a
non-blocking send (`select` with `default`) for RUN-124, and one goroutine
per record type for RUN-129. For PostgreSQL, write a batch as one multi-row
insert or a `COPY` inside one transaction; on failure fall back to one
transaction per record (RUN-131, RUN-132). The fallback is what makes a
duplicate-key record harmless, and other sections rely on that (for example
two arrivals with the same primary key). Classify errors by SQLSTATE rather
than by exception type (quirk under RUN-132). Record identifiers that the
database generates are specified in `01-domain-model-and-schema.md`.

**Logging.** Use structured logging with a `stream` attribute chosen by the
emitting component (RUN-160) and an `alert` attribute for the e-mail marker
(RUN-162). File layout, rotation and mail delivery are deployment concerns; a
reimplementation MAY write everything to standard output and leave routing to
the platform, provided the two attributes are preserved.

**Exit status.** Java `System.exit(-1)` is exit status 255.

## 6. Acceptance tests

Unless a test says otherwise, "the property store is empty" means that no
`transitclock.*` property is defined, and "resolve parameter X" means the
procedure of RUN-021 applied to the declaration of X in section 4.5.

Tests marked "existing test" hold for the Java system. Tests marked "derived"
state what the Java code does as read; none of them was run for this
document. Where a derived test pins a behavior this section calls a quirk,
the requirement says whether a reimplementation may differ.

Two tests pin behavior this section recommends not copying, so that a
reimplementation that differs does so knowingly: AT-RUN-034 (the session
opened before Core exists, RUN-052) and AT-RUN-036 (nothing is flushed or
stopped at shutdown, RUN-076 and RUN-086). Each says which of its steps a
reimplementation may change.

### 6.1 Configuration files

#### AT-RUN-001 — XML elements map to dot-joined property names

- Covers: RUN-005, RUN-006
- Source: derived (`ConfigFileReader.processChildren()`: the path of element names from the root, joined with `.`; value is the trimmed text; attributes are not read)

Given an empty property store
And a file `agency.xml` with this content:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<transitclock>
  <!-- a comment -->
  <core>
    <agencyId>
      02
    </agencyId>
    <maxDistanceFromSegment unit="m">60.0</maxDistanceFromSegment>
  </core>
  <modules>
    <optionalModulesList>org.transitclock.avl.GtfsRealtimeModule;org.transitclock.core.schedBasedPreds.SchedBasedPredsModule</optionalModulesList>
  </modules>
  <avl>
    <gtfsRealtimeFeedURI>http://127.0.0.1:8091/vehicle-positions</gtfsRealtimeFeedURI>
  </avl>
</transitclock>
```

When the file `agency.xml` is loaded
Then the line `Processing configuration file agency.xml` is written to standard output
And exactly these four properties are added to the store:

| Property | Value |
|---|---|
| `transitclock.core.agencyId` | `02` |
| `transitclock.core.maxDistanceFromSegment` | `60.0` |
| `transitclock.modules.optionalModulesList` | `org.transitclock.avl.GtfsRealtimeModule;org.transitclock.core.schedBasedPreds.SchedBasedPredsModule` |
| `transitclock.avl.gtfsRealtimeFeedURI` | `http://127.0.0.1:8091/vehicle-positions` |

#### AT-RUN-002 — The root element name is part of the property name

- Covers: RUN-006, RUN-009
- Source: derived (the walk starts at the document's child nodes, so the root element contributes the first name component); fixture `transitclock/src/main/resources/testConfig.xml` has root `<transitime>`

Given an empty property store
And a file `old.xml` with content `<transitime><core><agencyId>02</agencyId></core></transitime>`
When the file `old.xml` is loaded
Then the property `transitime.core.agencyId` has the value `02`
And the property `transitclock.core.agencyId` is not defined
And resolving parameter `transitclock.core.agencyId` gives null
And no error is reported.

#### AT-RUN-003 — Text beside child elements is ignored; an empty leaf defines an empty value

- Covers: RUN-006
- Source: derived (`processChildren()` recurses when an element has element children and otherwise stores `getTextContent().trim()`)

Given an empty property store
And a file `mixed.xml` with content `<transitclock><db>stray text<dbName>agency1</dbName></db><modules></modules></transitclock>`
When the file `mixed.xml` is loaded
Then the property `transitclock.db.dbName` has the value `agency1`
And the property `transitclock.db` is not defined
And the property `transitclock.modules` is defined and its value is the empty string.

#### AT-RUN-004 — Precedence: command line, then files in listed order, then defaults

- Covers: RUN-001, RUN-002, RUN-004, RUN-021
- Source: derived (every loader stores a property only when `System.getProperty(name) == null`; files are processed in the order of the `;`-separated list)

Given the process is started with `-Dtransitclock.db.dbType=postgresql` and `-Dtransitclock.configFiles=a.xml;b.xml`
And `a.xml` is `<transitclock><db><dbType>mysql</dbType><dbHost>hostA</dbHost><dbHost>hostA2</dbHost></db></transitclock>`
And `b.xml` is `<transitclock><db><dbHost>hostB</dbHost><dbName>nameB</dbName></db></transitclock>`
When configuration is loaded and the parameters are resolved
Then the values are:

| Parameter | Value | Reason |
|---|---|---|
| `transitclock.db.dbType` | `postgresql` | command line beats `a.xml` |
| `transitclock.db.dbHost` | `hostA` | first occurrence in `a.xml` beats the second, and `a.xml` beats `b.xml` |
| `transitclock.db.dbName` | `nameB` | defined only in `b.xml` |
| `transitclock.db.dbUserName` | null | defined nowhere; coded default is null |
| `transitclock.db.batchSize` | `100` | defined nowhere; coded default |

#### AT-RUN-005 — A properties file is loaded by full property name

- Covers: RUN-005, RUN-007, RUN-004
- Source: derived (`readPropertiesConfigFile()` uses the Java properties format and sets each key that is not yet set; boolean conversion does not trim)

Given the process is started with `-Dtransitclock.db.dbUserName=fromCommandLine`
And a file `site.properties` with these four lines, where the last line ends with one space character after `true`:

```
# database
transitclock.db.dbUserName=fromFile
transitclock.db.batchSize = 250
transitclock.avl.shouldProcessAvl=true 
```

When the file `site.properties` is loaded and the parameters are resolved
Then `transitclock.db.dbUserName` is `fromCommandLine`
And `transitclock.db.batchSize` is 250 (the properties format drops whitespace around the `=`)
And standard output contains the line `Setting property name transitclock.db.batchSize to value 250`
And standard output contains no `Setting property name transitclock.db.dbUserName` line
And `transitclock.avl.shouldProcessAvl` is false in the Java system, because the stored value is `true` followed by a space (a reimplementation that trims gives true; see the quirk under RUN-007).

#### AT-RUN-006 — The file format is chosen by a case-sensitive `.xml` suffix

- Covers: RUN-005
- Source: derived (`fileName.endsWith(".xml")`)

Given an empty property store
And a file `AGENCY.XML` with content `<transitclock><core><agencyId>02</agencyId></core></transitclock>`
When the file `AGENCY.XML` is loaded
Then it is read as a properties file
And the property `transitclock.core.agencyId` is not defined.

#### AT-RUN-007 — A missing or malformed configuration file does not stop the process

- Covers: RUN-008, RUN-002, RUN-007
- Source: derived (`processConfig()` catches the error of each file and continues; `readPropertiesConfigFile()` catches `IOException` only and reports it to standard error; `java.util.Properties.load()` raises `IllegalArgumentException("Malformed \\uxxxx encoding.")` for `\u` not followed by four hexadecimal digits, and keeps the last value of a repeated key)

Given the process is started with `-Dtransitclock.configFiles=missing.xml;broken.xml;good.xml`
And no file `missing.xml` exists
And `broken.xml` is `<transitclock><core><agencyId>99</core></transitclock>` (not well-formed)
And `good.xml` is `<transitclock><core><agencyId>02</agencyId></core></transitclock>`
When configuration is loaded
Then standard error contains a line starting `Error parasing XML file "missing.xml" :`
And standard error contains a line starting `Error parasing XML file "broken.xml" :`
And the process continues
And the property `transitclock.core.agencyId` has the value `02`.

Given instead `-Dtransitclock.configFiles=missing.properties;good.xml`
When configuration is loaded
Then standard error contains a line starting `Exception occurred reading in fileName missing.properties . `
And the property `transitclock.core.agencyId` has the value `02`.

Given instead `-Dtransitclock.configFiles=bad.properties;good.xml` where `bad.properties` is the single line `transitclock.gtfs.dirName=C:\users\gtfs`
When the Java system loads configuration
Then loading fails with an argument error whose message is `Malformed \uxxxx encoding.` and, for Core, the process ends before `main` runs (quirk under RUN-008)
And a reimplementation SHOULD instead report the file on standard error and continue, giving `transitclock.core.agencyId` = `02`.

Given a properties file with the two lines `a.b=1` and `a.b=2`, and `a.b` not otherwise defined
When it is loaded
Then the property `a.b` has the value `2` (RUN-007: the last occurrence wins).

#### AT-RUN-008 — Unknown property names are accepted silently

- Covers: RUN-009
- Source: fixture `transitclockPipelineTests/src/test/resources/transitclockConfigHsql.xml` (contains `<schedBasedPreds><beforeStartTimeMins>5</beforeStartTimeMins>`); derived (no validation exists)

Given an empty property store
And a file with content `<transitclock><schedBasedPreds><beforeStartTimeMins>5</beforeStartTimeMins></schedBasedPreds></transitclock>`
When the file is loaded and parameter `transitclock.schedBasedPreds.beforeStartTimeMinutes` is resolved
Then the property `transitclock.schedBasedPreds.beforeStartTimeMins` has the value `5`
And `transitclock.schedBasedPreds.beforeStartTimeMinutes` has its coded default, 60
And no error is reported by the Java system (a reimplementation may log a warning).

#### AT-RUN-009 — An explicitly named file is not split on `;`

- Covers: RUN-010
- Source: derived (`ConfigFileReader.processConfig(String)` passes its argument to the file reader unchanged; only the no-argument form splits `transitclock.configFiles`)

Given an empty property store
And files `a.xml` (`<transitclock><db><dbHost>hostA</dbHost></db></transitclock>`) and `b.xml` (`<transitclock><db><dbName>nameB</dbName></db></transitclock>`)
When the single-file load is called with the name `a.xml;b.xml`
Then it looks for one XML file named `a.xml;b.xml`
And standard error contains a line starting `Error parasing XML file "a.xml;b.xml" :`
And the failure is reported to the caller
And neither `transitclock.db.dbHost` nor `transitclock.db.dbName` is defined.

When the single-file load is called with the name `a.xml`
Then the property `transitclock.db.dbHost` has the value `hostA`.

When the single-file load is called with no name (null)
Then nothing is loaded and no error is reported.

### 6.2 Typed parameters

#### AT-RUN-010 — Boolean conversion

- Covers: RUN-021, RUN-022
- Source: derived (`BooleanConfigValue.convertFromString()`: first element, lower-cased, compared with `true`, `t`, `1`; no trimming)

Given a boolean parameter whose coded default is `true`
When the property store holds each value below for it
Then it resolves as shown:

| Stored value | Resolved |
|---|---|
| (not defined) | true (default) |
| `true` | true |
| `TRUE` | true |
| `T` | true |
| `1` | true |
| `false` | false |
| `0` | false |
| `yes` | false |
| `on` | false |
| (empty string) | false |
| ` true` (leading space) | false |
| `true;false` | true (only the first element is used) |
| `false;true` | false |

#### AT-RUN-011 — Numeric conversion, trimming and bad values

- Covers: RUN-021, RUN-022, RUN-024
- Source: derived (`IntegerConfigValue` / `DoubleConfigValue.convertFromString()` call `valueOf(first.trim())`; `ConfigValue.readValue()` catches the number-format error, logs it and uses the default)

Given the int parameter `transitclock.db.batchSize` (default 100) and the double parameter `transitclock.avl.maxSpeed` (default 31.3)
When the property store holds each value below
Then the parameter resolves as shown:

| Parameter | Stored value | Resolved | Error logged |
|---|---|---|---|
| `transitclock.db.batchSize` | `250` | 250 | no |
| `transitclock.db.batchSize` | ` 250 ` | 250 | no |
| `transitclock.db.batchSize` | `-5` | −5 | no |
| `transitclock.db.batchSize` | `250;300` | 250 | no |
| `transitclock.db.batchSize` | `2.5` | 100 | yes |
| `transitclock.db.batchSize` | `abc` | 100 | yes |
| `transitclock.db.batchSize` | (empty string) | 100 | yes |
| `transitclock.db.batchSize` | `3000000000` | 100 | yes (exceeds 32 bits) |
| `transitclock.avl.maxSpeed` | `40` | 40.0 | no |
| `transitclock.avl.maxSpeed` | `4e1` | 40.0 | no |
| `transitclock.avl.maxSpeed` | `fast` | 31.3 | yes |

And each logged error contains `occurred when converting parameter "<name>" value of <stored value> to a IntegerConfigValue` (or `DoubleConfigValue`)
And the process continues.

No row is rejected for being out of range: −5 is the resolved batch size
(what the writer then does is the quirk under RUN-130).

Forms the Java system also accepts, which a reimplementation MAY reject with
the same logged error and the default (RUN-022):

| Parameter | Stored value | Java resolves |
|---|---|---|
| `transitclock.db.batchSize` | `+250` | 250 |
| `transitclock.avl.maxSpeed` | `40d` | 40.0 |
| `transitclock.avl.maxSpeed` | `40f` | 40.0 |
| `transitclock.avl.maxSpeed` | `0x1.4p5` | 40.0 (hexadecimal: 1.25 × 2⁵) |
| `transitclock.avl.maxSpeed` | `Infinity` | +∞ |
| `transitclock.avl.maxSpeed` | `NaN` | NaN |
| `transitclock.avl.maxSpeed` | `infinity` | 31.3, error logged (case-sensitive) |

#### AT-RUN-012 — String values are not trimmed and are cut at the first `;`

- Covers: RUN-022, RUN-023
- Source: derived (`ConfigValue.readValue()` splits every value on `;`; `StringConfigValue.convertFromString()` returns element 0 unchanged)

Given the string parameter `transitclock.db.validateQuery` whose coded default is `SELECT 1`
When the property store holds each value below
Then the Java system resolves it as shown:

| Stored value | Resolved |
|---|---|
| (not defined) | `SELECT 1` |
| `select 2` | `select 2` |
| `select 2;` | `select 2` |
| `select 2; select 3` | `select 2` |
| `  select 2` (two leading spaces, set on the command line) | `  select 2` |
| (empty string) | (empty string) |

An implementation that does not cut plain strings at `;` (recommended under
RUN-023) resolves `select 2;` to `select 2;` and `select 2; select 3` to
`select 2; select 3`.

#### AT-RUN-013 — String-list splitting

- Covers: RUN-021, RUN-022, RUN-023, RUN-084
- Source: derived (Java `String.split(";")`: trailing empty strings are removed, others kept; elements are not trimmed)

Given the string-list parameter `transitclock.modules.optionalModulesList` whose coded default is the empty list
When the property store holds each value below
Then it resolves to the list shown:

| Stored value | Resolved list |
|---|---|
| (not defined) | `[]` |
| `A` | `["A"]` |
| `A;B` | `["A", "B"]` |
| `A;B;` | `["A", "B"]` |
| `A;;B` | `["A", "", "B"]` |
| `;A` | `["", "A"]` |
| `A; B` | `["A", " B"]` |
| (empty string) | `[""]` |
| `;` | `[]` (no error; logged as the default value) |
| `;;;` | `[]` |

For the last two rows a parameter of any other type fails in the Java system
with an unhandled index error (quirk under RUN-023); a reimplementation MUST
resolve such a parameter as if the value were the empty string.

#### AT-RUN-014 — A parameter without a default resolves to null and raises a marked error

- Covers: RUN-025, RUN-162
- Source: derived (`ConfigValue.readValue()` logs with `Markers.email()` only when `defaultValue == null && !defaultValueConfigured`)

Given an empty property store except `transitclock.core.agencyId=02`
When parameter `transitclock.core.timezone` (string, declared without a default) is resolved
Then its value is null
And one error is logged with the e-mail marker and the text `When reading parameter "transitclock.core.timezone" for agencyId=02 no valid value was configured and no default was specified so resulting value is null.`

When parameter `transitclock.db.dbHost` (string, explicit null default) is resolved
Then its value is null
And no error is logged.

#### AT-RUN-015 — Resolved parameters are logged, except the database password

- Covers: RUN-026
- Source: derived (`ConfigValue.commonConstructor()`; `DbSetupConfig` declares `transitclock.db.dbPassword` with `okToLogValue = false`)

Given the property store holds `transitclock.db.dbType=postgresql` and `transitclock.db.dbPassword=s3cret`
When parameters `transitclock.db.dbType`, `transitclock.db.batchSize` and `transitclock.db.dbPassword` are resolved
Then the configuration log stream receives an info line starting `Config param transitclock.db.dbType="postgresql" instead of the default of "mysql". `
And an info line starting `Config param transitclock.db.batchSize="100" (the default value). `
And no line containing `transitclock.db.dbPassword`
And no line containing `s3cret`.

#### AT-RUN-016 — Coded defaults of the parameters this section owns

- Covers: RUN-190, RUN-040, RUN-058, RUN-084, RUN-100, RUN-103
- Source: derived (the declarations in `configData/AgencyConfig.java`, `DbSetupConfig.java`, `CoreConfig.java`, `RmiConfig.java`, `applications/Core.java`, `gtfs/DbConfig.java`)

Given an empty property store
When each parameter below is resolved
Then its value is:

| Parameter | Value |
|---|---|
| `transitclock.core.agencyId` | null |
| `transitclock.db.dbName` | null |
| `transitclock.db.dbHost` | null |
| `transitclock.db.dbType` | `mysql` |
| `transitclock.db.dbUserName` | null |
| `transitclock.db.dbPassword` | null |
| `transitclock.db.socketTimeoutSec` | 0 |
| `transitclock.db.batchSize` | 100 |
| `transitclock.db.storeDataInDatabase` | true |
| `transitclock.db.validateQuery` | `SELECT 1` |
| `transitclock.hibernate.configFile` | `hsql_hibernate.cfg.xml` |
| `transitclock.core.pauseIfDbQueueFilling` | false |
| `transitclock.core.pidDirectory` | `/usr/local/transitclock/` |
| `transitclock.core.cacheReloadStartTimeStr` | (empty string) |
| `transitclock.core.cacheReloadEndTimeStr` | (empty string) |
| `transitclock.cache.core.daysPopulateHistoricalCache` | 0 |
| `transitclock.modules.optionalModulesList` | empty list |
| `transitclock.rmi.rmiPort` | 2099 |
| `transitclock.rmi.secondaryRmiPort` | 2098 |
| `transitclock.timeout.pollingRateSecs` | 30 |

#### AT-RUN-017 — The JMS server URL parameter resolves under its current name

- Covers: RUN-190
- Source: existing test `transitclock/src/test/java/org/transitclock/avl/AvlJmsClientModuleTest.java` `jmsServerUrlConfigKeyUsesCurrentName()`; the default value is from the declaration in `ipc/jms/JMSWrapper.java`

Given an empty property store
When parameter `transitclock.ipc.jmsServerURL` is resolved
Then its value is not null (existing test)
And its value is `jnp://localhost:1099` (derived from the declaration).

#### AT-RUN-018 — Every catalogue row holds

- Covers: RUN-190, RUN-027
- Source: derived (section 4.5 was generated from the 376 parameter declarations in the source)

Given an empty property store
When each parameter of section 4.5 that the reimplementation supports is resolved by the component named in its "Declared in" column
Then its value equals the "Default" column (null for `null` and for *none*)
And a parameter marked *(omitted)* has no value
And `transitclock.db.encryptionPassword`, whose default is not listed, is not compared
And for each name listed in more than one row, each declaring component gets the default of its own row.

#### AT-RUN-019 — A resolved parameter never changes

- Covers: RUN-012, RUN-020, RUN-028
- Source: derived (`ConfigValue` reads the property store only in its constructor and has no setter)

Given the property store holds `transitclock.db.batchSize=250`
And parameter `transitclock.db.batchSize` has been resolved to 250
When the property `transitclock.db.batchSize` is changed to `500` in the property store
And the configuration file that defines it is rewritten with the value `750`
And 60 seconds pass
Then reading the parameter still gives 250.

### 6.3 Agency, time zone and clock

#### AT-RUN-020 — Core cannot be created without an agency ID

- Covers: RUN-041
- Source: derived (`Core.createCore()` logs and returns null when `AgencyConfig.getAgencyId()` is null)

Given an empty property store
When the Core object is requested
Then no Core object is returned
And the error `No agencyId specified for when creating Core.` is logged
And `isCoreApplication()` is false.

Given the Core executable is started with no agency ID, a reachable database and `transitclock.core.pidDirectory = /tmp/tc/`
Then the Java system writes `/tmp/tc/null.pid`, logs the error above, logs `No optional modules to start up.`, and then logs a null error from the start of the first service interface; by then that interface (Predictions) has been exported and its binding under the name `null-PredictionsInterface` is scheduled (it normally completes), the other seven are not started, and the process is not terminated (quirk under RUN-041)
And a reimplementation SHOULD instead exit with a non-zero status before writing the process-ID file.

#### AT-RUN-021 — Core boots against the fixture and is a singleton

- Covers: RUN-055, RUN-056, RUN-057, RUN-061
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/CoreHarnessSmokeTest.java` `coreSingletonIsNotNullAfterBoot()` and `dbConfigExposesLoadedGtfsData()`
- Fixture: WMATA 5A (`transitclockIntegration/src/test/resources/gtfs/5A`), imported as configuration revision 1 into an empty in-memory database; configuration `transitclockPipelineTests/src/test/resources/transitclockConfigHsql.xml`; `transitclock.core.agencyId = 1`

Given the fixture has been imported and made the active revision
When the Core object is requested
Then a Core object is returned
And its transit configuration is present
And the transit configuration contains at least one route
And the transit configuration contains at least one block
And requesting the Core object again returns the same object.

(The last step is derived from `Core.getInstance()`; the others are the existing tests.)

#### AT-RUN-022 — The process time zone is the agency's

- Covers: RUN-042
- Source: fixture `transitclockIntegration/src/test/resources/gtfs/5A/agency.txt` (`agency_timezone` = `America/New_York`); derived (`Core` constructor calls `TimeZone.setDefault(Agency.getTimeZoneFromDb(agencyId))`)
- Fixture: as AT-RUN-021

Given the host's default time zone is `UTC`
And the fixture has been imported and made the active revision
When the Core object is created
Then the process default time zone is `America/New_York`
And the instant 1713974400000 ms (2024-04-24T16:00:00Z) formatted in the process default zone as `yyyy-MM-dd HH:mm:ss` is `2024-04-24 12:00:00` (New York is UTC−4 on that date).

#### AT-RUN-023 — The clock returns exactly the time that was set

- Covers: RUN-045
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/CoreHarnessSmokeTest.java` `setNowRoundTripsThroughClock()`
- Fixture: as AT-RUN-021

Given a running Core
When the system time is set to 1713974400000 ms
Then reading the system time returns 1713974400000 ms.

#### AT-RUN-024 — A set clock does not advance; a fresh Core uses the wall clock

- Covers: RUN-045
- Source: derived (`SettableSystemTime.get()` returns the stored value; `Core.systemTime` is initialized to `SystemCurrentTime`, which returns `System.currentTimeMillis()`)

Given a newly created Core on which the system time has never been set
When the system time is read at host time `h1` and the host clock is read immediately afterwards as `h2`
Then the value read is ≥ `h1` and ≤ `h2`.

Given the system time is then set to 1466437800000 ms (2016-06-20T15:50:00Z)
When 50 ms of host time pass and the system time is read twice
Then both reads return 1466437800000 ms
And `getSystemDate()` is the instant 2016-06-20T15:50:00Z.

#### AT-RUN-025 — The service-day and time helpers use the agency's zone

- Covers: RUN-060, RUN-042
- Source: derived (`Core` constructor: `new ServiceUtils(configData)`, `new Time(configData)`, each with `new GregorianCalendar(agency.getTimeZone())` of the first agency; `Time.getSecondsIntoDay()` is hour × 3600 + minute × 60 + second of that calendar). Arithmetic: 1466438318737 ms is 2016-06-20T15:58:38.737Z, which is 11:58:38 in `America/New_York` (UTC−4 on that date); 11 × 3600 + 58 × 60 + 38 = 43118
- Fixture: as AT-RUN-021 (the fixture's `agency.txt` has `agency_timezone` = `America/New_York`)

Given the host's time zone is UTC
And Core has booted against the fixture
Then the time helper's `getSecondsIntoDay(1466438318737)` is 43118 (not 57518, the value in UTC)
And the process default time zone is `America/New_York`.

### 6.4 Core startup

#### AT-RUN-030 — Command-line options of Core

- Covers: RUN-011
- Source: derived (`Core.processCommandLineOptions()`: `-h` prints help and calls `System.exit(0)`; a parse error calls `System.exit(-1)`)

| Command line | Result |
|---|---|
| `-h` | usage text on standard output; exit status 0; no database connection is attempted |
| `--help` | same |
| `-bogus` | a stack trace; exit status 255 (Java −1) |
| `-configRev` (no argument) | a stack trace; exit status 255 |
| `-c config.xml` | a stack trace; exit status 255 (Core has no `-c` option) |

#### AT-RUN-031 — Process-ID file path is a plain concatenation

- Covers: RUN-051
- Source: derived (`PidFile.createPidFile(CoreConfig.getPidFileDirectory() + AgencyConfig.getAgencyId() + ".pid")`; it calls `Files.createDirectories(path.getParent())` and catches `IOException` only; `Paths.get("1.pid").getParent()` is null)

Given `transitclock.core.agencyId = 1`
When Core starts with each directory value below
Then the process-ID file is written at the path shown, containing the decimal process ID and nothing else:

| `transitclock.core.pidDirectory` | File written |
|---|---|
| (not defined) | `/usr/local/transitclock/1.pid` |
| `/var/run/transitclock/` | `/var/run/transitclock/1.pid` |
| `/var/run/transitclock` | `/var/run/transitclock1.pid` |

And if the file cannot be written because of an I/O error (for example the directory is not writable), an error starting `Could not create PID file. ` is logged and startup continues.

| `transitclock.core.pidDirectory` | Java system | A reimplementation SHOULD |
|---|---|---|
| (empty string) | startup aborts at step 3 of RUN-050 with a null error; no file, no database session, no Core object | write `1.pid` in the current directory and continue |
| `run_` | the same | write `run_1.pid` in the current directory and continue |
| `run/` | `run/1.pid` is written (the directory `run` is created) | the same |

#### AT-RUN-032 — A bad optional module does not stop the others or Core

- Covers: RUN-050, RUN-059, RUN-082, RUN-084, RUN-085
- Source: derived (`Core.main()` calls `Module.start(name)` for each name and ignores the boolean result; `Module.start()` catches every exception and logs `Could not run module {}`)
- Fixture: as AT-RUN-021

Given `transitclock.modules.optionalModulesList = org.transitclock.NoSuchModule;org.transitclock.core.schedBasedPreds.SchedBasedPredsModule`
When Core starts
Then the log contains, in this order, `Starting up optional modules specified via transitclock.modules.optionalModulesList param:`, `Starting up optional module org.transitclock.NoSuchModule`, an error containing `Could not run module org.transitclock.NoSuchModule`, and `Starting up optional module org.transitclock.core.schedBasedPreds.SchedBasedPredsModule`
And a thread named `SchedBasedPredsModule-1` is running
And the service interfaces are started afterwards.

Given instead that `transitclock.modules.optionalModulesList` is not defined
When Core starts
Then the log contains `No optional modules to start up.`
And a thread named `TimeoutHandlerModule-1` is running (RUN-059).

Given instead a list whose first name is a module class that fails during its own initialization (for example one of its parameters is set to `;`) and whose second name is `org.transitclock.core.schedBasedPreds.SchedBasedPredsModule`
Then in the Java system no `Could not run module` error is logged, `SchedBasedPredsModule` is not started and no service interface is started (quirk under RUN-082)
And a reimplementation MUST instead log `Could not run module <first name>`, start `SchedBasedPredsModule` and start the service interfaces.

#### AT-RUN-033 — Startup cache reload windows

- Covers: RUN-065, RUN-066, RUN-067
- Source: derived (`Core.populateCaches()`: each pass starts from the current host time and steps back with `DateUtils.addDays(endDate, -1)`)

Given the process default time zone is `UTC` and the host clock reads 2024-04-24T16:00:00Z (1713974400000 ms) throughout
And both cache-reload time strings are empty
When the reload runs with each value of `transitclock.cache.core.daysPopulateHistoricalCache`
Then the caches are asked to load these windows, in this order:

| Days | Calls (cache: window start – window end, UTC) |
|---|---|
| 0 | none |
| 1 | trip history: 04-23 16:00 – 04-24 16:00; frequency average: same; per-stop: same; schedule average: same |
| 2 | trip history: 04-23 16:00 – 04-24 16:00; frequency average: same; trip history: 04-22 16:00 – 04-23 16:00; frequency average: same; per-stop: 04-23 16:00 – 04-24 16:00; per-stop: 04-22 16:00 – 04-23 16:00; schedule average: 04-23 16:00 – 04-24 16:00; schedule average: 04-22 16:00 – 04-23 16:00 |

Given instead `transitclock.core.cacheReloadStartTimeStr = 04-20-2024 00:00:00`, `transitclock.core.cacheReloadEndTimeStr = 04-21-2024 00:00:00` and days = 2
When the reload runs
Then exactly three loads are requested, each for the window 2024-04-20 00:00:00 – 2024-04-21 00:00:00 in the agency's zone (here equal to the host's zone), in the order trip history, frequency average, per-stop
And the schedule average cache is not loaded.

Given instead only `transitclock.core.cacheReloadStartTimeStr` is set and days = 0
When the reload runs
Then nothing is loaded (the explicit window needs both strings).

#### AT-RUN-034 — The session opened before Core exists uses the configured database name only

- Covers: RUN-052, RUN-101
- Source: derived (`Core.main()`: `HibernateUtils.getSession()` → `getSessionFactory(DbSetupConfig.getDbName(), false)`; in `getSessionFactory` the name is the configured name, else the argument, and here both are the configured name)

Given `transitclock.core.agencyId = 02`, `transitclock.db.dbType = postgresql`, `transitclock.db.dbHost = db` and a database configuration file that sets no connection URL
When the Java Core executable reaches step 4 of RUN-050

| `transitclock.db.dbName` | Pool name requested in step 4 | URL built (RUN-103) | A reimplementation MUST use |
|---|---|---|---|
| `tc02` | `tc02` | `jdbc:postgresql://db/tc02?reWriteBatchedInserts=true` | the same |
| (unset) | null | `jdbc:postgresql://db/null?reWriteBatchedInserts=true` | name `02`, URL `jdbc:postgresql://db/02?reWriteBatchedInserts=true` |

And in the second row, if creating the pool for that URL fails, the Java system logs `Could not create SessionFactory for dbName=null` and aborts startup (RUN-050 step 4). The pool creation does fail when the server has no database called `null` (observed on PostgreSQL).
And in the first row the session is not used for any statement and is still open when `main` returns.

#### AT-RUN-035 — A service interface that cannot start does not stop the others

- Covers: RUN-050
- Source: derived (`AbstractServer` constructor: `catch (Exception e) { logger.error(Markers.email(), "For agencyId={} error occurred when constructing a RMI {}", …) }`; `Core.startRmiServers()` calls the eight `start` functions one after another and each only returns its singleton)
- Fixture: as AT-RUN-021

Given `transitclock.core.agencyId = 1`
And the start of the Vehicles interface fails while the interface object is being constructed (in the Java system: exporting the object raises an exception)
When Core starts
Then one error is logged with the e-mail marker and the text `For agencyId=1 error occurred when constructing a RMI VehiclesServer`
And the Predictions interface, started before it, is available
And the Config, ServerStatus, Commands, CacheQuery, PredictionAnalysis and HoldingTime interfaces, started after it, are available
And `main` returns normally and the process keeps running.

#### AT-RUN-036 — Nothing is flushed, stopped or removed at shutdown

- Covers: RUN-075, RUN-076, RUN-086, RUN-137
- Source: derived (`Core.main()` registers one shutdown hook, which only closes the cache manager; `DataDbLogger`, `DbQueue` and `Module` have no stop or flush operation; `PidFile` has no delete)
- Fixture: as AT-RUN-021, with `transitclock.core.pidDirectory` set to a writable directory `D/`

Given a running Core for agency `1` with one optional module started
When the process receives SIGTERM
Then standard output contains, in order, `Calling shutdown hook.`, `Closing cache...` and `Cache closed.` (or `Cache close failed.` in place of the last when the cache manager cannot be closed)
And the process ends without waiting for any module thread or writer thread
And the file `D/1.pid` still exists and still holds the process ID of the ended process
And no code of any module is told that the process is ending.

Given the same Core, whose `AvlReport` writer is held back so that 10 records are queued and none is committed
When the process receives SIGTERM
Then after the process has ended the `AvlReports` table holds none of the 10 records.

A reimplementation SHOULD differ in the last scenario (drain the queues with a bounded timeout, porting note under RUN-076) and MAY remove the process-ID file; if it does either, its tests state the new behavior.

### 6.5 Module framework

#### AT-RUN-040 — Module thread names

- Covers: RUN-081
- Source: derived (`Module.start()` uses `NamedThreadFactory(getClass().getSimpleName())`; `NamedThread.threadNameWithCounter()` keeps one process-wide counter per name, starting at 1)

Given a process in which no module has been started
When module class `org.transitclock.avl.GtfsRealtimeModule` is started, then `org.transitclock.core.TimeoutHandlerModule`, then `org.transitclock.avl.GtfsRealtimeModule` again
Then the three worker threads are named `GtfsRealtimeModule-1`, `TimeoutHandlerModule-1` and `GtfsRealtimeModule-2`.

#### AT-RUN-041 — Starting a module by name

- Covers: RUN-080, RUN-082
- Source: derived (`Module.start(String, String)`: reflection lookup of a one-`String` constructor inside a `try` that logs and returns false on any exception)

| Name passed | Result | Log |
|---|---|---|
| `org.transitclock.core.schedBasedPreds.SchedBasedPredsModule` | true; thread `SchedBasedPredsModule-<n>` started | none |
| `org.transitclock.NoSuchModule` | false | error `Could not run module org.transitclock.NoSuchModule` |
| `java.lang.String` (exists, has a one-string constructor, is not a module) | false | error `Could not run module java.lang.String` |
| `java.lang.Object` (exists, has no one-string constructor) | false | error `Could not run module java.lang.Object` |
| (empty string) | false | error `Could not run module ` |
| ` org.transitclock.core.schedBasedPreds.SchedBasedPredsModule` (leading space) | false | error `Could not run module  org.transitclock.core.schedBasedPreds.SchedBasedPredsModule` |

#### AT-RUN-042 — A module that fails ends alone

- Covers: RUN-083
- Source: derived (`NamedThread.run()` catches `Throwable`, logs with `Markers.email()` unless it is an `OutOfMemoryError`, in which case it calls `System.exit(-1)`)

Given `transitclock.core.agencyId = 02` and two started modules, `A` (thread `A-1`) and `B` (thread `B-1`)
When the `run` procedure of `A` raises a runtime error with message `boom`
Then standard error contains a line starting `Throwable "boom" occurred at `
And one error is logged with the e-mail marker and the text `Unexpected Throwable occurred which will cause thread A-1 to terminate for agencyId=02`
And thread `A-1` has ended and the `run` procedure of `A` is not called again
And thread `B-1` is still running
And the process is still running.

The test MUST NOT assert that no thread named `A-<n>` exists afterwards: the
Java system may hold an idle replacement thread `A-2` on which nothing runs
(quirk under RUN-083).

### 6.6 Database connection

#### AT-RUN-050 — Connection URL construction

- Covers: RUN-103, RUN-101
- Source: derived (`HibernateUtils.createSessionFactory()`; arithmetic: for `mysql` the timeout is multiplied by 1000, so 5 s gives 5000)

Given the database configuration file sets no `hibernate.connection.url`
When a read-write pool is created for agency ID `02` with the parameters of each row
Then the connection URL is:

| `dbType` | `dbHost` | `dbName` | `socketTimeoutSec` | URL |
|---|---|---|---|---|
| `postgresql` | `localhost` | (unset) | 0 | `jdbc:postgresql://localhost/02?reWriteBatchedInserts=true` |
| `postgresql` | `db:5432` | `transitclock` | 0 | `jdbc:postgresql://db:5432/transitclock?reWriteBatchedInserts=true` |
| `postgresql` | `db` | `web` | 5 | `jdbc:postgresql://db/web?connectTimeout=5&socketTimeout=5&reWriteBatchedInserts=true` |
| (unset → `mysql`) | `h` | `db1` | 0 | `jdbc:mysql://h/db1` |
| `mysql` | `h` | `db1` | 5 | `jdbc:mysql://h/db1?connectTimeout=5000&socketTimeout=5000` |
| `hsqldb:mem` | `x` | `y` | 5 | `jdbc:hsqldb:mem://x/y?connectTimeout=5&socketTimeout=5` |
| `postgresql` | (unset) | (unset) | 0 | `jdbc:postgresql://null/02?reWriteBatchedInserts=true` |

#### AT-RUN-051 — A URL in the database configuration file wins

- Covers: RUN-103, RUN-100
- Source: fixture `transitclockPipelineTests/src/test/resources/hsql_pipeline_test_hibernate.cfg.xml` (`hibernate.connection.url` = `jdbc:hsqldb:mem:xdb`); derived (the URL is built only when the configured one is null or empty)

Given `transitclock.hibernate.configFile = hsql_pipeline_test_hibernate.cfg.xml`
And `transitclock.db.dbType = postgresql`, `transitclock.db.dbHost = elsewhere`, `transitclock.db.dbName = other`
When a read-write pool is created for agency ID `1`
Then the connection URL is `jdbc:hsqldb:mem:xdb`
And the pool is cached under the name `other`.

#### AT-RUN-052 — Database name and pool identity

- Covers: RUN-101, RUN-102, RUN-107
- Source: derived (`HibernateUtils.getSessionFactory()`: name = configured name or agency ID, `-ro` appended for read-only, pools cached by name)

| `transitclock.db.dbName` | Agency ID in the request | Read-only | Pool name |
|---|---|---|---|
| (unset) | `02` | no | `02` |
| (unset) | `02` | yes | `02-ro` |
| `web` | `02` | no | `web` |
| `web` | `halifax` | no | `web` |
| `web` | `02` | yes | `web-ro` |

And two requests that produce the same pool name receive the same pool
And after "discard all pools", the next request for that name receives a new pool.

Rows 1 and 2 are a Core process (no `transitclock.db.dbName`: the database is
named after the agency). Rows 3 to 5 are a REST or web process started with
`transitclock.db.dbName=web`: every request, whatever agency it names, goes to
the one web database, which is why such a process cannot read an agency
database directly and reaches agency data through that agency's Core
(RUN-107).

#### AT-RUN-053 — Credentials from parameters override the file

- Covers: RUN-104
- Source: derived (`createSessionFactory()` sets `hibernate.connection.username` / `password` only when the parameter is non-null); fixture `transitclock/src/main/resources/hsql_hibernate.cfg.xml` (user `sa`)

Given the database configuration file `hsql_hibernate.cfg.xml`, which sets user `sa`
When a pool is created with `transitclock.db.dbUserName` unset
Then the connection user is `sa`.

When a pool is created with `transitclock.db.dbUserName = tc` and `transitclock.db.dbPassword = s3cret`
Then the connection user is `tc` and the password is `s3cret`
And the info line logged for the pool contains `username=tc, and configured password`
And no log line contains `s3cret`.

#### AT-RUN-054 — Database configuration file lookup

- Covers: RUN-100
- Source: derived (`createSessionFactory()`: `new File(name)`; if it does not exist, `new File(classLoader.getResource(name).getFile())`; if that does not exist either, error and continue. For a resource inside a JAR the URL is `jar:file:…!/name`, whose file part names no existing file)

| `transitclock.hibernate.configFile` | File system | Bundled resources | Result |
|---|---|---|---|
| `/etc/tc/pg.cfg.xml` | exists | — | the file is used |
| `hsql_hibernate.cfg.xml` | no such file in the working directory | bundled as a plain file in a class-path directory (IDE, test harness) | the bundled resource is used |
| `hsql_hibernate.cfg.xml` | no such file in the working directory | bundled inside the executable JAR | Java: error `Could not load in hibernate config file hsql_hibernate.cfg.xml`; pool creation continues without file settings. A reimplementation that embeds the file SHOULD use the embedded copy |
| `hsql_hibernate.cfg.xml` | a file of that name exists in the working directory | bundled | the file in the working directory is used |
| `nowhere.cfg.xml` | absent | absent | error `Could not load in hibernate config file nowhere.cfg.xml`; pool creation continues without file settings |

#### AT-RUN-055 — Creating a pool creates the missing tables

- Covers: RUN-106
- Source: fixture `transitclockPipelineTests/src/test/resources/hsql_pipeline_test_hibernate.cfg.xml` (schema mode `update`, empty in-memory database `jdbc:hsqldb:mem:xdb`); derived (`AnnotatedClassesList.addAnnotatedClasses()` registers the same record types for every pool). The pipeline test harness depends on this: it imports the fixture into that empty database without creating a schema first.

Given an empty database and the fixture database configuration file
When the first pool for agency ID `1` is created
Then a table exists for each record type listed in RUN-106 (table and column definitions are in `01-domain-model-and-schema.md`)
And a row can be inserted into and read back from the vehicle-location table.

#### AT-RUN-056 — Read-only pool URL

- Covers: RUN-105, RUN-101, RUN-102
- Source: derived (`createSessionFactory(dbName, true)`: `dbUrl = config.getProperty("hibernate.ro.connection.url"); config.setProperty("hibernate.connection.url", dbUrl);` — a null value makes `java.util.Properties.setProperty` raise a null error; an empty value falls through to URL construction)

Given `transitclock.db.dbName = tc`, `transitclock.db.dbType = postgresql`, `transitclock.db.dbHost = db`
When a read-only pool is requested

| `hibernate.ro.connection.url` in the database configuration | Result |
|---|---|
| `jdbc:postgresql://replica/tc` | pool `tc-ro` connects to `jdbc:postgresql://replica/tc`; the info line `using read only connection url jdbc:postgresql://replica/tc` is logged |
| present, empty | pool `tc-ro` is built with URL `jdbc:postgresql://db/tc-ro?reWriteBatchedInserts=true` |
| absent | Java: the request fails; the error `Could not create SessionFactory for dbName=tc-ro` is logged; no pool is cached. A reimplementation MAY instead use the read-write URL |

#### AT-RUN-057 — `hibernate.connection.url` as a property

- Covers: RUN-103
- Source: derived (Hibernate 6.5.3, read from the jar: `Environment` static initializer copies `System.getProperties()`; `Configuration.reset()` starts from the builder's settings, which start from `Environment.getProperties()`; `Configuration.configure(File)` does `properties.putAll(builder.getSettings())` after the file is read); all five rows observed

Given `transitclock.db.dbType = postgresql`, `transitclock.db.dbHost = db`, `transitclock.db.dbName = tc`
When a read-write pool is created

| Property `hibernate.connection.url` on the command line | `hibernate.connection.url` in the database configuration file | URL used |
|---|---|---|
| (not defined) | (not set) | `jdbc:postgresql://db/tc?reWriteBatchedInserts=true` |
| `jdbc:postgresql://p/x` | (not set) | `jdbc:postgresql://p/x` |
| (not defined) | `jdbc:postgresql://f/y` | `jdbc:postgresql://f/y` |
| `jdbc:postgresql://p/x` | `jdbc:postgresql://f/y` | `jdbc:postgresql://f/y` |
| `jdbc:postgresql://p/x` | set with the name `connection.url` (no prefix) to `jdbc:postgresql://f/y` | `jdbc:postgresql://f/y` |

### 6.7 Write pipeline

#### AT-RUN-060 — Vehicle locations are stored asynchronously

- Covers: RUN-120, RUN-121, RUN-130
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/DbPersistenceBehaviorTest.java` `avlReportsAreWrittenToDbAfterProcessing()`
- Fixture: as AT-RUN-021

Given a running Core with `transitclock.db.storeDataInDatabase` at its default (true)
And the clock is set to 1466437800000 ms
When an AVL report for vehicle `v-db-avl` at (38.953562, −77.447485) (stop `14253`) with time 1466437800000 ms and block assignment `SE-08` is processed
And the clock is set to 1466438280000 ms (8 minutes later)
And an AVL report for vehicle `v-db-avl` at (38.951704, −77.383009) (stop `13056`) with time 1466438280000 ms and block assignment `SE-08` is processed
Then, polling the database every 100 ms for at most 10 000 ms, the vehicle-location table comes to hold at least 2 rows for vehicle `v-db-avl`.

(The existing test draws its start time from a counter that begins at 1466437800000 ms and is shared between its four test methods, so in a given run the two times may be later by a few milliseconds or by multiples of 8 minutes; the second report is always exactly 8 minutes after the first.)

#### AT-RUN-061 — Arrivals and departures are stored asynchronously

- Covers: RUN-120, RUN-121
- Source: existing test `DbPersistenceBehaviorTest.java` `arrivalDepartureRecordsAreWrittenToDbAfterAdvancement()`
- Fixture: as AT-RUN-021

Given the two AVL reports of AT-RUN-060 processed for vehicle `v-db-ad`
Then within 10 000 ms the arrivals/departures table holds at least 1 row for vehicle `v-db-ad`.

#### AT-RUN-062 — Stored arrivals and departures carry the assignment

- Covers: RUN-120
- Source: existing test `DbPersistenceBehaviorTest.java` `persistedArrivalDepartureRecordsCarryExpectedMetadata()`
- Fixture: as AT-RUN-021

Given the two AVL reports of AT-RUN-060 processed for vehicle `v-db-meta`
When at least one arrivals/departures row for vehicle `v-db-meta` has appeared (within 10 000 ms)
Then the first row returned has vehicle ID `v-db-meta`, block ID `SE-08`, trip ID `868588900`
And its stop ID is `14253` or `13056`.

#### AT-RUN-063 — Both an arrival and a departure are stored

- Covers: RUN-120, RUN-121
- Source: existing test `DbPersistenceBehaviorTest.java` `bothArrivalAndDepartureVariantsArePersistedForTheAdvancement()`
- Fixture: as AT-RUN-021

Given the two AVL reports of AT-RUN-060 processed for vehicle `v-db-variants`
Then within 10 000 ms the arrivals/departures table holds at least 2 rows for vehicle `v-db-variants`
And at least one of them is an arrival
And at least one of them is a departure.

#### AT-RUN-064 — Predictions for a predictable vehicle are stored

- Covers: RUN-120, RUN-121
- Source: existing test `transitclockPipelineTests/src/test/java/org/transitclock/pipelinetests/MatchProcessorBehaviorTest.java` `generateResultsOfMatch_predictableVehicleQueuesPredictionsToDb()`
- Fixture: as AT-RUN-021 (the configuration file sets `transitclock.core.maxPredictionTimeForDbSecs = 900`)

Given a running Core and a vehicle that has been matched to block `SE-08` and is predictable
When the results of its match are generated
Then within the test's polling timeout the predictions table holds at least 1 row for that vehicle.

(The exact AVL inputs of this test are specified with the matching tests in `06-matching.md` and `08-prediction-generation.md`; only the storage outcome is asserted here.)

#### AT-RUN-065 — With storage disabled every record is discarded

- Covers: RUN-123, RUN-058
- Source: derived (`DbQueue.add()` returns true immediately when `shouldStoreToDb` is false)

Given a write pipeline created with "store" = false
When 3 vehicle-location records and 2 prediction records are added
Then every `add` returns true
And the reported queue size stays 0
And after 2 000 ms the vehicle-location and prediction tables hold no rows.

#### AT-RUN-066 — Fill level and level index

- Covers: RUN-124, RUN-125
- Source: derived (capacity 500 000; level = `1.0 − (500000 − size) / 500000` in 64-bit floating point; index = number of thresholds in [0.5, 0.8, 1.0] that are ≤ level). The "Level" column is the exact double printed with its shortest round-trip representation.

| Queue size | Level | Index |
|---|---|---|
| 0 | 0.0 | 0 |
| 100 000 | 0.19999999999999996 | 0 |
| 249 999 | 0.49999800000000005 | 0 |
| 250 000 | 0.5 | 1 |
| 350 000 | 0.7 | 1 |
| 399 999 | 0.799998 | 1 |
| 400 000 | 0.8 | 2 |
| 499 999 | 0.999998 | 2 |
| 500 000 | 1.0 | 3 |

#### AT-RUN-067 — Rising alerts and the full queue

- Covers: RUN-124, RUN-126
- Source: derived (`DbQueue.add()`; the percentage is the level × 100 formatted with one decimal: 250 000 ÷ 500 000 = 50.0 %, 400 000 ÷ 500 000 = 80.0 %, 500 000 ÷ 500 000 = 100.0 %)

Given a write pipeline for agency `02` with storage enabled, whose `AvlReport` writer is prevented from draining
When vehicle-location records are added one at a time
Then the adds have these results:

| Add number | Returns | Marked alert logged by this add |
|---|---|---|
| 1 … 249 999 | true | none |
| 250 000 | true | `DataDbLogger queue filling up  for projectId=02 and type AvlReport. It is now at 50.0% capacity with 250000 elements already in the queue.` |
| 250 001 … 399 999 | true | none |
| 400 000 | true | `DataDbLogger queue filling up  for projectId=02 and type AvlReport. It is now at 80.0% capacity with 400000 elements already in the queue.` |
| 400 001 … 499 999 | true | none |
| 500 000 | true | `DataDbLogger queue filling up  for projectId=02 and type AvlReport. It is now at 100.0% capacity with 500000 elements already in the queue.` |
| 500 001 | false | none; an unmarked error starting `DataDbLogger queue is now completely full for projectId=02and type AvlReport. LOSING DATA!!! Failed to store object=[` |

And after add 500 001 the queue still holds exactly the first 500 000 records
And adds to the `Prediction` queue of the same pipeline are unaffected.

#### AT-RUN-068 — Falling alert

- Covers: RUN-125, RUN-127, RUN-130
- Source: derived (`DbQueue.drain()` removes `min(size, batchSize)` records and then, every time, tests `indexOfLevel(queueLevel() + 0.10) < indexOfLevelWhenMessageLogged`; `queueLevel()` is `1.0 - (double) remainingCapacity / totalCapacity`). The arithmetic, in IEEE 754 doubles:

| Size after the drain | remaining ÷ 500 000 | level = 1.0 − that | level + 0.10 | index |
|---|---|---|---|---|
| 399 900 | 0.2002 | 0.7998000000000001 | 0.8998 | 2 |
| 350 100 | 0.2998 | 0.7001999999999999 | 0.8001999999999999 | 2 |
| 350 000 | 0.3 | 0.7 | 0.7999999999999999 | 1 |
| 349 900 | 0.3002 | 0.6998 | 0.7998 | 1 |
| 200 100 | 0.5998 | 0.4002 | 0.5002 | 1 |
| 200 000 | 0.6 | 0.4 | 0.5 | 1 |
| 199 900 | 0.6002 | 0.39980000000000004 | 0.4998 | 0 |

  `<P>` for the last row is 0.39980000000000004 × 100 = 39.980000000000004, printed with one decimal as `40.0`.

Given `transitclock.db.batchSize = 100`
And the `AvlReport` queue of agency `02` was filled, with its writer held back, to exactly 400 000 records (AT-RUN-067: remembered index 2, maximum level 0.8)
And no more records are added
When the writer is released and drains the queue to empty, 100 records per batch
Then exactly two marked alerts are logged while it does so:

| Logged by the drain that leaves | index(level + 0.10) | Remembered index before → after | Marked alert |
|---|---|---|---|
| 399 900 … 350 100 (499 drains) | 2 | 2 → 2 | none |
| 350 000 | 1 | 2 → 1 | `DataDbLogger queue emptying out somewhat  for projectId=02 and type AvlReport. It is now at 70.0% capacity with 350000 elements already in the queue. The maximum capacity was 80.0%.` |
| 349 900 … 200 000 (1 500 drains) | 1 | 1 → 1 | none |
| 199 900 | 0 | 1 → 0 | `DataDbLogger queue emptying out somewhat  for projectId=02 and type AvlReport. It is now at 40.0% capacity with 199900 elements already in the queue. The maximum capacity was 70.0%.` |
| 199 800 … 0 (1 999 drains) | 0 | 0 → 0 | none |

(The second alert reports 70.0 % as the maximum because the maximum is reset to the current level, 0.7, when the first alert is raised, and no add has raised it since. Each message has two spaces after `somewhat`.)

And if records are then added again, the next rising alert is the 50.0 % alert of AT-RUN-067 at size 250 000, because the remembered index is 0.

These sizes depend on the floating-point expression of RUN-125: exact arithmetic would raise the first alert one batch later (at 349 900), which RUN-125 and RUN-127 do not allow.

#### AT-RUN-069 — Pause when filling

- Covers: RUN-128
- Source: derived (`DbQueue.add()`: sleep 10 s when `shouldPauseToReduceQueue && level > 0.2`; 100 000 ÷ 500 000 computed as `1.0 − 400000/500000` is 0.19999999999999996 in 64-bit floating point, which is not greater than 0.2; 100 001 gives 0.200002)

Given a write pipeline created with "pause when filling" = true whose `AvlReport` writer is prevented from draining
When records are added one at a time
Then adds 1 to 100 000 return without sleeping
And add 100 001 returns true after sleeping 10 seconds in the calling thread
And every later add also sleeps 10 seconds while the size stays above 100 000.

Given the same pipeline created with "pause when filling" = false
Then no add sleeps.

#### AT-RUN-070 — Batches hold at most `transitclock.db.batchSize` records and keep queue order

- Covers: RUN-129, RUN-130, RUN-135
- Source: derived (`DbQueue.drain()` calls `drainTo(buffer, batchSize)`; one writer per queue; 250 = 100 + 100 + 50)

Given `transitclock.db.batchSize = 100`
And a pipeline whose `AvlReport` writer is paused
And 250 vehicle-location records R1 … R250 are added in that order
When the writer is released
Then it commits exactly three transactions, containing R1–R100, R101–R200 and R201–R250 in that order
And within each transaction the records are inserted in queue order
And the writer's thread name is `DbQueue-2` when the pipeline is the first created in the process (the `AvlReport` queue is the second of the ten).

#### AT-RUN-071 — A record the database rejects is dropped; its batch neighbours are stored

- Covers: RUN-131, RUN-132
- Source: derived (`processBatchOfData()` rolls back and calls `processSingleObject()` for each record of the batch; a failure that is not of the connection class is logged and not retried)

Given a database in which a vehicle-location row with the primary key of record R2 already exists
And a pipeline whose `AvlReport` writer is paused
And records R1, R2, R3 are added in that order (R1 and R3 have keys not present in the database)
When the writer is released
Then the batch transaction containing R1, R2 and R3 fails and is rolled back
And R1 is then committed in its own transaction
And R2 fails in its own transaction, is logged, and is not retried
And R3 is then committed in its own transaction
And the table ends with the pre-existing row, R1 and R3
And a record R4 added afterwards is stored normally.

#### AT-RUN-072 — A connection failure during an individual write is retried until it succeeds

- Covers: RUN-132, RUN-135, RUN-137
- Source: derived (`processSingleObject()` loops with a 1 000 ms sleep while `shouldKeepTryingBecauseConnectionException()` is true)

Given a pipeline with records R1 and R2 queued in that order
And the batch write has failed and R1 is being written individually
And every attempt to write R1 fails with a connection-class error for 3 attempts, after which the database is reachable
When the writer runs
Then R1 is attempted 4 times, with a 1 000 ms pause after each failure
And the message `Encountered database connection exception so will sleep for 1000 msec and will then try again.` is logged 3 times
And R1 is committed before R2
And neither record is lost.

#### AT-RUN-073 — Queue size reporting covers the prediction queue only

- Covers: RUN-140, RUN-125
- Source: derived (`DataDbLogger.queueSize()` and `queueLevel()` return those of `predictionQueue`)

Given a pipeline whose writers are prevented from draining
When 7 vehicle-location records and 3 prediction records are added
Then the reported queue size is 3
And the reported fill level is 1.0 − 499 997 ÷ 500 000 = 5.999999999950489e-06 (RUN-125), not exactly 0.000006.

#### AT-RUN-074 — A lost connection discards the pools and the batch is retried

- Covers: RUN-133, RUN-131, RUN-102
- Source: derived (`processBatchOfData()`: when the root cause is a `SocketTimeoutException`, a `SocketException`, or an `SQLException` whose message contains `statement closed`, it logs with `Markers.email()`, calls `HibernateUtils.clearSessionFactory()` and obtains a new factory, then writes the batch records individually)

Given a pipeline for agency `02` with records R1 and R2 queued in that order
And the commit of the batch containing R1 and R2 fails with a socket error
And the database accepts connections again immediately afterwards
When the writer runs
Then one error is logged with the e-mail marker, starting `Had a connection problem to the database.`
And all cached connection pools are discarded and a new pool is created for the agency
And R1 and then R2 are each committed in their own transaction on the new pool
And the table ends with exactly one row for R1 and one row for R2.

#### AT-RUN-075 — A batch size below 1 stores nothing

- Covers: RUN-130, RUN-129, RUN-022
- Source: derived (`DbQueue.drain()`: `queue.drainTo(buff, 0)` returns 0, then `Thread.sleep(1000)` and repeat while the buffer is empty; `processBatchOfData()`: `new ArrayList<Object>(-5)` raises an argument error before the session is opened, caught by `processData()`, which logs and sleeps 1 second)

Given a write pipeline with storage enabled and 3 records in the `AvlReport` queue

| `transitclock.db.batchSize` | Java system after 10 seconds | A reimplementation SHOULD |
|---|---|---|
| `0` | the queue still holds 3 records; nothing was written; no error was logged | refuse to start, naming the parameter |
| `-5` | the queue still holds 3 records; nothing was written; about ten errors starting `Error writing data to database via DataDbLogger.` were logged by each of the ten writers | refuse to start, naming the parameter |
| `1` | the 3 records were committed in 3 transactions, in queue order | the same |

### 6.8 Logging

#### AT-RUN-080 — The logging backend is bound

- Covers: RUN-160
- Source: existing test `transitclock/src/test/java/org/transitclock/logging/Slf4jBindingTest.java` `loggerFactoryIsLogback()`

Given the Core program with its bundled dependencies
When the logging facade is asked for its backend
Then the backend is the real logging implementation (logback), not a no-operation fallback.

(For a reimplementation: log calls made through the application's logging API reach the configured outputs; see AT-RUN-081.)

#### AT-RUN-081 — An info event reaches an attached output exactly once

- Covers: RUN-160
- Source: existing test `transitclock/src/test/java/org/transitclock/logging/Slf4jBindingTest.java` `infoLogReachesAttachedAppender()`

Given a collecting output attached to the root of the logging system
And the root level set to info
When a component logs the info message `slf4j-binding-canary`
Then the collecting output has received exactly 1 event
And that event's formatted message is `slf4j-binding-canary`.

#### AT-RUN-082 — Log file location

- Covers: RUN-161, RUN-009
- Source: derived (`logback.xml`: `LOG_FILE_ROOT` = `${transitclock.logging.dir:-/Logs}/${transitclock.core.agencyId:-DEFAULT}/core/%d{yyyy/MM/dd}`; file name pattern `${LOG_FILE_ROOT}/<stream>.log.gz`, whose active file omits the compression suffix)

Given the bundled `logback.xml` and a process default time zone of `UTC`
When an event is written to each stream below at 2024-04-24T16:00:00Z with the properties shown
Then the event is appended to the file shown:

| `transitclock.logging.dir` | `transitclock.core.agencyId` | Stream | File |
|---|---|---|---|
| (unset) | (unset) | `core` | `/Logs/DEFAULT/core/2024/04/24/core.log` |
| (unset) | `02` | `avl` | `/Logs/02/core/2024/04/24/avl.log` |
| `/var/log/tc` | `02` | `configParams` | `/var/log/tc/02/core/2024/04/24/configParams.log` |

And both properties are honoured when they are defined only in a configuration file named by `transitclock.configFiles`, because Core loads that file before it initializes logging (RUN-050 step 1).

#### AT-RUN-083 — Marked events are distinguishable

- Covers: RUN-162, RUN-163
- Source: derived (`Markers.email()` returns the marker named `EMAIL`; the bundled `logback.xml` defines no mail appender)

Given the default logging configuration
When the marked error of AT-RUN-014 is raised
Then the event is written to the `configParams` stream
And the event carries the marker `EMAIL` (in a reimplementation, its alert attribute)
And no e-mail is sent.

## 7. Open questions

Items tagged **Unverified** could not be settled by reading the code alone.

1. **`hibernate.connection.url` as a property (RUN-103, 4.2).** The merge
   order (system properties first, the database configuration file on top)
   was read from the classes of Hibernate 6.5.3 and is stated in RUN-103 and
   AT-RUN-057. It was confirmed by running AT-RUN-057. The owner may prefer
   the opposite priority (command line over file), which is what RUN-004
   gives every other property; a reimplementation that chooses it must say
   so.
2. **Unverified — "first agency" (RUN-042, RUN-060).** With more than one
   agency row in a revision, the time zone is taken from the first row the
   query returns. No ordering was found in the code read for this section;
   see `01-domain-model-and-schema.md` for the query. GTFS requires all
   agencies of a feed to share one time zone, so this matters only for
   malformed feeds.
3. **Unverified — error class of a rejected record (RUN-132, AT-RUN-071).**
   The drop-versus-retry decision depends on which Hibernate exception class
   the driver's error is mapped to. RUN-132 tabulates the mapping by SQLSTATE
   as read from Hibernate 6.5.3. The common cases were confirmed on PostgreSQL
   (Quirk under RUN-132); the rest, and MySQL, were not, and a driver that
   reports an unusual SQLSTATE for a common error would change the outcome.
4. **Class-typed parameter with an unknown class (RUN-029).** The Java
   behavior (null value, no logged error, and a failed class initialization
   when the parameter has a default) is established from the code. The open
   point is the recommendation: this section says a reimplementation SHOULD
   log the conversion error and use the default; the owner should confirm.
5. **Schedule-based cache in explicit-window mode (RUN-066).** The load of
   the schedule-based historical average cache is commented out in the
   explicit-window branch but present in the day-window branch. Whether this
   is intended is a question for the owner.
6. **Catalogue effect entries.** Three entries could not be worded with
   confidence from the declaring class alone and defer to their owning
   sections: the meaning of `transitclock.core.blockactiveForTimeAfterSecs`
   = −1, and the direction of the clamps
   `transitclock.traveltimes.maxSegmentSpeedMps` /
   `minSegmentSpeedMps`, whose coded descriptions appear to contradict their
   names.
7. **Account parameters.** `transitclock.avl.amigocloud.apiToken`,
    `transitclock.avl.transloc.apiKey`,
    `transitclock.sfmta.login`, `transitclock.sfmta.password` and
    `transitclock.predAccuracy.apiKey` belong to particular agencies' accounts.
    A reimplementation gives them no default. The owner should confirm whether
    any of these integrations is still in use.
8. **Should the quirks be kept?** This section marks several behaviors as
    quirks and recommends not copying them (string truncation at `;`,
    untrimmed booleans, non-fatal missing configuration file, pid-path
    concatenation, a Core that keeps running with no agency ID or with no
    service interface, a batch size below 1, monitor that sees only the
    prediction queue, no flush at shutdown). Each is a compatibility decision for the owner; the acceptance
    tests above state the Java behavior and say where a reimplementation may
    differ.
