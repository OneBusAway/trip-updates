# 03 — Utilities

> **Tie-breaker.** Where this section and the Java code disagree, the Java code
> decides, except where the section states a departure on purpose. See
> [00-conventions.md](00-conventions.md#the-tie-breaker-the-java-decides).

## 1. Scope

This section specifies the shared helper code that the rest of TransitClock
calls: geometry on latitude/longitude pairs, time-of-day and date handling,
number and string formatting, the CSV reading and writing base classes, the
clock abstraction, encryption of stored passwords, e-mail sending, file
download and archive helpers, and the threading helpers.

It was derived from these Java packages in the `transitclock` module:

- `org.transitclock.utils` (all classes)
- `org.transitclock.utils.csv`
- `org.transitclock.utils.threading`
- `org.transitclock.misc`

and from the existing tests in
`transitclock/src/test/java/org/transitclock/utils/`.

Left to other sections:

- The entity classes `Location`, `Vector`, `VectorWithHeading` and `Extent`,
  including `Vector.length()`, `Vector.angle()` and `Vector.heading()`:
  `01-domain-model-and-schema.md`. This section specifies every function in
  `utils/Geo`, which those classes delegate to.
- The configuration framework (`ConfigValue` classes, how a property gets its
  value): `02-configuration-and-runtime.md`.
- Statistics helpers (`org.transitclock.statistics`):
  `09-travel-times-and-prediction-accuracy.md`.
- `AvlExecutor`, the bounded AVL work queue that rejects a new report when it
  is full, lives in `org.transitclock.avl`: `05-avl-ingestion.md`.
- What each GTFS and AVL CSV file contains: `04-gtfs-import.md` and
  `05-avl-ingestion.md`. This section specifies only the reading and writing
  behavior that every CSV file inherits.

## 2. Concepts

- **Location** — a WGS 84 point: latitude and longitude in decimal degrees,
  both 64-bit floats.
- **Vector** (also called a **segment**) — an ordered pair of locations
  `(L1, L2)`: the straight piece of a route shape from `L1` to `L2`.
- **Time of day** — an integer count of seconds after midnight of a service
  day. It can be negative or greater than 86 400.
- **Epoch time** — milliseconds since 1970-01-01T00:00:00Z, a 64-bit integer.
- **Default zone** — the process-wide time zone. In the Core process it is the
  agency's time zone (see UTIL-061). Functions in this section that are
  described as using "the default zone" have no zone parameter in Java.
- **Zone-bound Time object** — an instance of the Java class `Time` created
  for one named time zone. It converts between epoch times and wall-clock
  values in that zone.
- **Wall-clock time** — the hour, minute and second that a clock on the wall
  shows in a given zone, including any daylight-saving shift.
- **System time** — the system's notion of "now" as an epoch time. It is the
  real clock in normal operation and the time of the AVL report being replayed
  in playback mode (see UTIL-110).
- **Fixed-decimal format** — a number rendered with an exact count of digits
  after the decimal point, as defined in UTIL-040.
- **Supplemental file** — an optional CSV file that overrides or adds columns
  to a standard GTFS file. Some columns that are required in the standard
  file may be absent from a supplemental file.
- **Email marker** — a tag attached to an error log message that means "notify
  an operator". A deployment can route tagged messages to e-mail (see RUN-162
  in `02-configuration-and-runtime.md`).

## 3. Requirements

### 3.1 Classification of every class in scope

Each class is classified as one of:

- **Port** — its results change system output or stored data; port the
  behavior exactly as specified below.
- **Plumbing** — it exists only because of how Java works; replace it with the
  named Go facility. Any behavior worth keeping is stated as a requirement.
- **Dead** — no production caller was found by searching all modules
  (`*.java`, `*.jsp`, `*.jspf`, excluding tests); do not port.

| Class | Classification | Used by | Go replacement or note |
|---|---|---|---|
| `utils/Geo` | Port | matching, GTFS import, API, AVL modules | Section 3.2, 3.3 |
| `utils/Time` | Port | everywhere | Section 3.4. `Time.sleep` is plumbing (`time.Sleep`). `timeOfDayAmPmStr` is dead. |
| `utils/SystemTime`, `SystemCurrentTime`, `SettableSystemTime` | Port (as an interface) | `Core`, caches, playback | Section 3.5; a `Clock` interface with a real and a settable implementation |
| `utils/IntervalTimer` | Plumbing | log messages | `time.Now()` / `time.Since()`. `elapsedMsecStr()` and `elapsedNanoSec()` have no caller other than `toString()` |
| `utils/PlaybackIntervalTimer` | Port | `PlaybackModule`, `PlaybackPredictionAccuracyModule` | UTIL-113 |
| `utils/Timer` | Plumbing | `ipc/rmi/AbstractServer` | `time.Ticker` in a goroutine; UTIL-207 |
| `utils/TimeZoneSetter` | Port (one parameter) | `applications/AvlReportsFromDbToCsv` | UTIL-114 |
| `utils/MathUtils` | Port | REST API data classes, AVL modules, `CloudwatchService` | Section 3.6 |
| `utils/StringUtils` | Port | GTFS writers, API, monitors, reports | Sections 3.3 and 3.7. `sortIds` is dead |
| `utils/OrderedCollection` | Port | `db/structs/Route` | Section 3.8 |
| `utils/MapKey` | Plumbing | cache and lookup map keys in eight classes | A comparable Go struct per key type; UTIL-150 |
| `utils/ConcurrentHashMapNullKeyOk` | Plumbing | `core/dataCache/VehicleDataCache` | A mutex-guarded `map[string]V`; UTIL-151 |
| `utils/TrimmableArrayList` | Plumbing | `ipc/data/IpcPredictionsForRouteStopDest` | A Go slice. It only reduces memory; it has no observable behavior |
| `utils/ClassInstantiator` | Plumbing | the twelve `*Factory` classes that create an implementation from a class name | A registry `map[string]func() T`; UTIL-152 |
| `utils/Encryption` | Port | `db/webstructs/WebAgency` | Section 3.10 |
| `utils/EmailSender` | Port | `monitoring/*`, `gtfs/GtfsUpdatedModule` | Section 3.11; `net/smtp` |
| `utils/ChinaGpsOffset` | Port (Legacy) | `api/data/ApiTransientLocation`, `avl/AvlCsvWriter`, `applications/OffsetGtfsLocsForChina` | Section 3.12 |
| `utils/HttpGetFile` | Port | `gtfs/HttpGetGtfsFile`, `gtfs/GtfsUpdatedModule` | Section 3.13; `net/http` |
| `utils/Zip` | Port | `applications/GtfsFileProcessor` (unzip), `maintenance/ArchiveOldFiles` (zip) | Section 3.13; `archive/zip` |
| `utils/Gzip` | Port (`compress`, `isGzipFile`) | `maintenance/ArchiveOldFiles` | Section 3.13; `compress/gzip`. `uncompress` is dead |
| `utils/csv/CsvBase`, `CsvBaseReader` | Port | every GTFS reader and struct, `AvlCsvReader`, `AvlCsvRecord` | Section 3.15 |
| `utils/csv/CsvWriterBase` | Port | GTFS writers, `AvlCsvWriter` | Section 3.15 |
| `utils/threading/BoundedExecutor` | Port (as a contract) | `AvlJmsClientModule`, `custom/DbAvlReader`, `custom/SiriLikeModule`, `custom/aws/AvlSqsClientModule` | UTIL-200; a buffered channel used as a semaphore |
| `utils/threading/NamedThread`, `NamedThreadFactory` | Port (as a contract) | `modules/Module`, `AvlExecutor`, `DbQueue`, `Timer`, the modules above | UTIL-203 to UTIL-205; goroutine with `recover` |
| `utils/threading/LoggingThreadPoolExecutor` | Dead | none | Its log call also uses `%s` placeholders that the logger does not expand |
| `utils/threading/ThreadTest` | Dead | none | A developer `main` |
| `misc/HibernateTest` | Dead | none | A developer `main` that times database inserts |
| `misc/Test` | Dead | none | Logs three fixed test messages |

**[UTIL-001]** (Core) A reimplementation MUST provide the behavior of every
class marked Port in the table above, to the extent required by the tier of
each requirement that specifies it, and MAY omit every class marked Dead.
*Source: caller search across all modules.*

### 3.2 Geometry (`Geo`)

All geometry is done in 64-bit floating point (IEEE-754 binary64). Angles
passed to trigonometric functions are in radians. `rad(x)` and `deg(x)` are
defined by UTIL-018, and every other section that converts between degrees and
radians uses that definition.

**[UTIL-018]** (Core) *Degrees, radians and order of evaluation.* `rad(x)` is
the single IEEE-754 double-precision multiplication
`x × 0.017453292519943295` (Java `Math.toRadians`), and `deg(x)` is the single
multiplication `x × 57.29577951308232` (Java `Math.toDegrees`). Neither is
`x × π / 180` (or `x × 180 / π`) evaluated as two operations, which gives a
different last bit for some inputs (for example `rad(38.953651)` is
0.6798694656227817, not 0.6798694656227816).

Every formula of this subsection MUST be evaluated one operation at a time,
with the grouping shown by its parentheses and otherwise from left to right,
each intermediate result rounded to binary64. `a²` means `a × a`. A
multiplication MUST NOT be combined with a following addition or subtraction
into a single fused multiply-add, and the algebra MUST NOT be rearranged.
*Source: `utils/Geo.java` (every call of `Math.toRadians` and
`Math.toDegrees`); JDK 21 `java/lang/Math.java` `toRadians()`, `toDegrees()`
and the constants `DEGREES_TO_RADIANS`, `RADIANS_TO_DEGREES`.*

**Porting note:** The last bit matters. Neighbouring shape points have nearly
equal longitudes, so the subtraction `rad(lonB) − rad(lonA)` cancels most of
the significant digits and a one-bit difference in either term survives into
the distance: the first segment of AT-UTIL-009 is 251.28849959545104 m with
`rad` as defined and 251.28849959434754 m with `x × π / 180`. Stop path
lengths built from such distances then feed integer truncations (for example
`08-prediction-generation.md` PRED-014) in which the last bit decides between
two adjacent millisecond values, and the millisecond values are stored and
compared by tests.

In Go write the constants as literals and make the conversion explicit so
that the compiler cannot fuse it into a neighbouring operation:

```go
const degToRad = 0.017453292519943295
const radToDeg = 57.29577951308232

func rad(x float64) float64 { return float64(x * degToRad) }
func deg(x float64) float64 { return float64(x * radToDeg) }
```

`x * (math.Pi / 180)` is the same as `x * degToRad`, because the constant
expression is evaluated exactly and rounds to the same binary64 value;
`x * math.Pi / 180` is not, because it is two rounded operations. The Go
compiler is allowed to fuse `x*y + z` and `x*y − z` into one fused
multiply-add, and does so on arm64, ppc64, s390x and riscv64 (not on amd64 by
default). The language guarantees that an explicit conversion `float64(x*y)`
rounds the product first; an assignment to a variable does not. So write
every product that feeds an addition or a subtraction as `float64(x * y)`:
in UTIL-011 `float64(x*x) + float64(y*y)`, in UTIL-014
`float64(v*v) + float64(d1*d1) - float64(d2*d2)` and
`float64(d1*d1) - float64(along*along)`, in UTIL-013
`lat + deg(...)`, and inside `rad` and `deg` themselves (they are inlined, and
without the conversion `rad(lonB) − rad(lonA)` is fused, which was measured to
change 199 153 of 200 000 random distances near latitude 39°, some by more
than 30 000 units in the last place).

One difference remains that a port cannot remove by care alone: Java's
`Math.cos` and Go's `math.Cos` are different implementations. On JDK 21 and
Go 1.25 (arm64) they returned different results, never more than one unit in
the last place apart, for about 26 % of 200 000 angles between −90° and 90°;
Java's own `StrictMath.cos` differed from `Math.cos`
for about 0.5 % of them, so the result also varies between Java platforms.
With `rad`, the order of evaluation and the explicit conversions as above, a
Go `distance` (UTIL-011) agreed bit for bit with Java for about 88 % of
random point pairs and was within 4 units in the last place for the rest.
Acceptance tests in this specification therefore give exact expected values
for `rad` and `deg` (AT-UTIL-008) and a tolerance for anything that passes
through a cosine (AT-UTIL-009). `sqrt` is correctly rounded in both languages
and is identical.

**[UTIL-010]** (Core) The following constants MUST have exactly these values.

| Name | Value | Type | Meaning |
|---|---|---|---|
| `RADIUS_OF_EARTH_IN_METERS` | 6 371 000 | 64-bit float | Earth radius used by every distance and offset calculation |
| `KPH_TO_MPS` | 0.277778 | 32-bit float | kilometres per hour to metres per second |
| `MPH_TO_MPS` | 0.44704 | 32-bit float | miles per hour to metres per second |
| `MPS_TO_MPH` | `1.0 / 0.44704`, computed in 32-bit float | 32-bit float | metres per second to miles per hour |

`converKmPerHrToMetersPerSecond(kmh)` returns `kmh × KPH_TO_MPS` in 32-bit
float arithmetic. *Source: `utils/Geo.java` constants.*

**Quirk:** `KPH_TO_MPS` is the rounded literal 0.277778, not 1/3.6. Speeds
converted with it are high by 0.8 parts per million. Copy the literal so that
stored speeds match.

**[UTIL-011]** (Core) The distance in metres between two locations
`A = (latA, lonA)` and `B = (latB, lonB)` MUST be computed with the
equirectangular approximation:

```
x = (rad(lonB) − rad(lonA)) × cos((rad(latA) + rad(latB)) / 2)
y = rad(latB) − rad(latA)
distance = sqrt(x² + y²) × 6371000
```

Each of the four coordinates is converted with `rad` (UTIL-018) first, and
the differences and the sum are taken between the converted values; it is not
`rad` of a difference of degrees. `x²` and `y²` are `x × x` and `y × y`, their
sum is rounded before the square root, and the multiplication by 6371000 comes
last.

This is the distance function used everywhere a requirement in this
specification says "distance" between two points, including `Location.distance`
and `Vector.length`. The longitude difference is not wrapped at ±180°.
*Source: `utils/Geo.java` `distance(Location, Location)`.*

**Quirk:** Two locations on either side of the 180° meridian are reported as
almost a full circumference apart. A reimplementation need not fix this, but
if it does, results for agencies that do not straddle the meridian do not
change.

**[UTIL-012]** (Legacy) The haversine distance MUST be computed as:

```
dLat = rad(latB − latA);  dLon = rad(lonB − lonA)
a = sin²(dLat/2) + sin²(dLon/2) × cos(rad(latA)) × cos(rad(latB))
distance = 6371000 × 2 × atan2(sqrt(a), sqrt(1 − a))
```

Here, unlike UTIL-011, the two differences are taken in degrees and then
converted. `sin²(u)` is `sin(u) × sin(u)`, and the second term is evaluated
from left to right:
`((sin(dLon/2) × sin(dLon/2)) × cos(rad(latA))) × cos(rad(latB))`. Its only
caller is the agency-specific
`custom/sfmta/SfmtaTrackerDataProcessor`. No Core computation uses it.
*Source: `utils/Geo.java` `distanceHaversine()`.*

**[UTIL-013]** (Core) Offsetting a location `L = (lat, lon)` by `deltaX` metres
east and `deltaY` metres north MUST produce:

```
newLat = lat + deg(deltaY / 6371000)
newLon = lon + deg(deltaX / (cos(rad(lat)) × 6371000))
```

The cosine uses the latitude of the original location, not of the result.
The order of operations is as written: the product `cos(rad(lat)) × 6371000`
is formed first and `deltaX` is divided by it; `deltaY` is divided by 6371000;
each quotient is converted with `deg` (UTIL-018) and then added.
*Source: `utils/Geo.java` `offset()`.*

**[UTIL-014]** (Core) The following three functions take a location `P` and a
vector `V = (L1, L2)`. Each MUST start from the same four quantities, where
`distance` is UTIL-011:

```
d1 = distance(P, L1)
d2 = distance(P, L2)
v  = distance(L1, L2)
along = (v² + d1² − d2²) / (2 × v)        (only when v ≠ 0)
```

The numerator is evaluated from left to right as
`((v × v) + (d1 × d1)) − (d2 × d2)` and then divided by the product `2 × v`.
`along` is the distance from `L1` to the foot of the perpendicular dropped
from `P` onto the line through `L1` and `L2`. The functions then differ only
in what they return, as in this table. Rows are tested in order and the first
matching row applies.

| Condition | `distance(P, V)` | `distanceIfMatch(P, V)` | `matchDistanceAlongVector(P, V)` |
|---|---|---|---|
| `v == 0.0` | `d1` | NaN | `0.0` |
| `along <= 0.0` | `d1` | NaN | `0.0` |
| `along > v` | `d2` | NaN | `v` |
| otherwise | `sqrt(max(d1² − along², 0))` | `sqrt(max(d1² − along², 0))` | `along` |

- `distance(P, V)` is the shortest distance from the point to the segment.
- `distanceIfMatch(P, V)` is the same distance, but NaN when the nearest point
  of the segment is one of its ends (or the segment has zero length).
- `matchDistanceAlongVector(P, V)` is how far along the segment, in metres
  from `L1`, the nearest point is. It is clamped to `[0, v]`.

The comparisons are exactly as written: `along` equal to zero is treated as
"before the start", and `along` equal to `v` is treated as inside the segment.
The clamp of `d1² − along²` to zero exists because rounding error can make it
slightly negative when `P` lies on the segment.
*Source: `utils/Geo.java` `distance(Location, Vector)`, `distanceIfMatch()`,
`matchDistanceAlongVector()`.*

**Porting note:** The method is the law of cosines applied to three
equirectangular distances, each computed at its own mean latitude. It is not a
planar projection followed by a dot product. A reimplementation that projects
the points to a plane first will differ in the low-order digits, which is
enough to change which of two nearly equidistant segments wins a spatial
match. Implement the formula as written.

**[UTIL-015]** (Core) `headingOK(vehicleHeading, segmentHeading,
allowableDelta)` decides whether a vehicle's heading is compatible with a
segment's heading. All three arguments are 32-bit floats in degrees. It MUST
be computed as:

1. If `vehicleHeading` is NaN, return true.
2. `delta = |vehicleHeading − segmentHeading|`.
3. While `delta > 360`, subtract 360 from `delta`.
4. If `delta > 180`, set `delta = 360 − delta`.
5. Return `delta < allowableDelta` (strictly less).

A NaN `segmentHeading` or NaN `allowableDelta` gives false, because every
comparison with NaN is false. *Source: `utils/Geo.java` `headingOK()`.*

**[UTIL-016]** (Extended) `rightOffsetBeginningLoc(L1, L2, distance)` and
`rightOffsetEndLoc(L1, L2, distance)` shift one end of a segment sideways.
They are used when a shape is drawn along a street centre line and the two
directions of travel need to be separated (see `04-gtfs-import.md`, stop path
processing). Let `θ` be `Vector(L1, L2).angle()`: the direction of the vector
in radians measured counter-clockwise from due east (defined in
`01-domain-model-and-schema.md`). Then:

```
deltaX = distance × sin(θ)
deltaY = distance × (−cos(θ))
rightOffsetBeginningLoc = offset(L1, deltaX, deltaY)      (UTIL-013)
rightOffsetEndLoc       = offset(L2, deltaX, deltaY)
```

A positive `distance` moves the point to the right of the direction of travel;
a negative one moves it to the left. *Source: `utils/Geo.java`
`rightOffsetBeginningLoc()`, `rightOffsetEndLoc()`.*

**[UTIL-017]** (Extended) `rightOffsetVertex(L1, vertex, L2, distance)` shifts
an interior shape point so that the two segments meeting at it both move
`distance` metres to the right. With `a1 = Vector(L1, vertex).angle()` and
`a2 = Vector(vertex, L2).angle()`, it MUST be computed as:

1. `between = π − (a1 − a2)`. No normalisation is applied; `between` lies in
   the open interval (−π, 3π).
2. `stubAngle = −between / 2 + a2`.
3. `stubLength = distance / sin(between / 2)`.
4. If `|between| < rad(10)` (UTIL-018; 0.17453292519943295), set
   `stubLength = 0`.
5. If `|stubLength| > |distance × 1.5|`, set `stubLength = distance × 1.5`.
6. `stubX = stubLength × cos(stubAngle)`; `stubY = stubLength × sin(stubAngle)`.
7. Return `offset(vertex, stubX, stubY)`.

*Source: `utils/Geo.java` `rightOffsetVertex()`.*

**Quirk:** Step 5 replaces an over-long stub with `+1.5 × distance` even when
`stubLength` was negative, which reverses the direction of the offset for
that vertex. This can only happen at a turn sharper than about 96° whose
angles also make `sin(between / 2)` negative. Step 4 handles a reversal where
`a1 − a2 = π` but not one where `a1 − a2 = −π` (for example travelling east
and turning back west), which instead produces a stub of `1.5 × distance`
pointing along the original direction of travel. A reimplementation that
needs to reproduce stored offset shapes must copy both behaviors; one that
re-imports GTFS may fix them.

### 3.3 Number formatting

**[UTIL-040]** (Core) A **fixed-decimal format with N decimals** MUST render a
64-bit float as follows.

- At least one digit before the decimal point, then a `.`, then exactly N
  digits. No thousands separators, no exponent.
- The value is rounded to N decimals using round-half-even applied to the
  exact binary value of the float. Because most decimal fractions are not
  exactly representable, a value written as `2.675` (which is stored as
  2.67499999…) renders as `2.67`, and `0.125` (exact) renders as `0.12`.
- A negative value has a leading `-`, including when it rounds to zero:
  −0.001 with 2 decimals renders as `-0.00`.
- NaN renders as `NaN`.
- A 32-bit float argument is first widened to the 64-bit float with the same
  value, then formatted.

*Source: `java.text.DecimalFormat` with patterns `0.0`, `0.00`, `0.000`,
`0.00000`, `0.000000` in `utils/Geo.java`, `utils/StringUtils.java`,
`utils/Time.java`.*

**Quirk:** The Java formatters take their decimal separator from the JVM's
default locale, so a JVM started with a German locale writes `1,50`. A
reimplementation MUST always write `.`; no deployment is known to depend on
the locale-specific form, and CSV output breaks with it.

**Quirk:** Positive and negative infinity render as `∞` and `-∞` (U+221E) in
Java. No caller is known to pass an infinity. A reimplementation may render
them differently.

**Porting note:** Go's `strconv.FormatFloat(v, 'f', N, 64)` implements the same
rule. It was compared with JDK 21 `DecimalFormat` on 200 000 random values at
1, 2, 3, 5 and 6 decimals with no difference (a throwaway check, not a test in
this repository). One JDK anomaly was seen: a value whose shortest decimal
form is exactly 5 × 10^−(N+1), such as 0.0005 at 3 decimals, renders as
`0.000` in the JDK although its binary value is just above the tie. In 200 000
ties at each of those five precisions only 0.0005 at 3 decimals and 0.000005 at
5 decimals differed. Do not copy that.

**[UTIL-041]** (Core) The formatting functions MUST behave as in this table.
"N" is the number of decimals of UTIL-040. Special cases are checked before
formatting.

| Function | Argument type | N | Suffix | Special cases |
|---|---|---|---|---|
| `Geo.format(x)` — latitudes and longitudes | float64 | 5 | none | none |
| `Geo.distanceFormat(x)` | float64, or nullable float64 | 2 | `m` | null → `null`; NaN → `NaN` (no suffix); exactly the largest finite float64 → `Double.MAX_VALUE` |
| `Geo.oneDigitFormat(x)` | float64 | 1 | none | none |
| `Geo.headingFormat(x)` | float32 | 1 | ` deg` (with a leading space) | NaN → `NaN` (no suffix) |
| `Geo.speedFormat(x)` | float32 | 1 | `m/s` | NaN → `NaN` (no suffix) |
| `StringUtils.oneDigitFormat(x)` | float64 | 1 | none | none |
| `StringUtils.twoDigitFormat(x)` | float64 | 2 | none | none |
| `StringUtils.threeDigitFormat(x)` | float64 | 3 | none | none |
| `StringUtils.sixDigitFormat(x)` | float64 | 6 | none | none |
| `StringUtils.percentFormat(f)` | float64 fraction | 2, applied to `f × 100` | `%` | NaN → `NaN%` |

*Source: `utils/Geo.java`, `utils/StringUtils.java`.*

These functions appear in stored and published output, not only in logs:
`Geo.format` writes coordinates in AVL CSV files and SIRI output,
`StringUtils.twoDigitFormat` writes `shape_dist_traveled` in generated
`stop_times.txt` files, and `StringUtils.oneDigitFormat` writes values in
SIRI output and report JSON. `sixDigitFormat` is called only by
agency-specific SFMTA code. The sections that own those outputs name the
function they use.

**[UTIL-042]** (Extended) `StringUtils.distanceFormat(d)` MUST return the
distance with one decimal and a unit: if `d > 3000.0` it returns
`oneDigitFormat(d / 1000.0)` followed by `km`, otherwise `oneDigitFormat(d)`
followed by `m`. A NaN argument gives `NaNm`. It is a different function from
`Geo.distanceFormat`. *Source: `utils/StringUtils.java` `distanceFormat()`.*

**[UTIL-043]** (Extended) `StringUtils.memoryFormat(n)` renders a byte count
(64-bit integer) for monitoring messages. Starting with unit ` bytes` (with a
leading space): while `n >= 10000` and the unit is not yet `TB`, divide `n` by
1024 using integer division and move to the next unit in the sequence `KB`,
`MB`, `GB`, `TB` (no leading space). The result is `n` with `,` between groups
of three digits, followed by the unit. *Source: `utils/StringUtils.java`
`memoryFormat()`.*

**[UTIL-044]** (Core) `Time.secondsStr(msec)` MUST convert the 64-bit integer
`msec` to a 32-bit float, divide by 1000 in 32-bit float arithmetic, and
format the result with 1 decimal (UTIL-040). `Time.minutesStr(msec)` does the
same with a divisor of 60 000. `Time.elapsedTimeStr(msec)` MUST return
`secondsStr(msec)` followed by ` sec` when `|msec| < 120000`, and
`minutesStr(msec)` followed by ` min` otherwise. *Source: `utils/Time.java`
`secondsStr()`, `minutesStr()`, `elapsedTimeStr()`.*

**Quirk:** The Javadoc of `elapsedTimeStr` says the switch from seconds to
minutes happens at one minute and that the suffixes are " sec" or " msec".
The code switches at two minutes and uses " sec" and " min".

### 3.4 Time

#### Constants and zones

**[UTIL-060]** (Core) The time constants MUST have these values. Each has a
second name (`SEC_IN_MSECS`, `MIN_IN_MSECS`, `HOUR_IN_MSECS`, `DAY_IN_MSECS`,
`WEEK_IN_MSECS`, `YEAR_IN_MSECS`, `MIN_IN_SECS`, `HOUR_IN_SECS`,
`DAY_IN_SECS`, `HOUR_IN_MINS`, `MSEC_IN_NSECS`) with the same value.

| Name | Value |
|---|---|
| `MS_PER_SEC` | 1 000 |
| `MS_PER_MIN` | 60 000 |
| `MS_PER_HOUR` | 3 600 000 |
| `MS_PER_DAY` | 86 400 000 |
| `MS_PER_WEEK` | 604 800 000 |
| `MS_PER_YEAR` | 31 536 000 000 (365 days; leap years are ignored) |
| `SEC_PER_MIN` | 60 |
| `SEC_PER_HOUR` | 3 600 |
| `SEC_PER_DAY` | 86 400 |
| `MIN_PER_HOUR` | 60 |
| `NSEC_PER_MSEC` | 1 000 000 |

*Source: `utils/Time.java` constants.*

**[UTIL-061]** (Core) Every function in this section that formats or parses a
date or time without taking a zone MUST use the default zone. In the Core
process the default zone is the time zone of the first agency of the active
configuration revision, read from the database at startup before any other
data is read or written (see `02-configuration-and-runtime.md`, startup
sequence). The batch programs install a zone themselves: the GTFS importer
uses the `agency_timezone` of the first agency in the feed's `agency.txt`,
and the travel-time updater uses the first agency in the database (see
`04-gtfs-import.md` and `09-travel-times-and-prediction-accuracy.md`). In the
REST API and web processes nothing installs a zone, so the default zone is
the time zone of the server process. *Source: `applications/Core.java` constructor
(`TimeZone.setDefault`); static `SimpleDateFormat` fields of
`utils/Time.java`.*

**Quirk:** In Java, parsing a text that names a zone (for example
`11-23-2013 23:55:00.123 PST`) permanently switches the shared formatter it
uses to that zone, so later output of the same layout is in the wrong zone. Do
not reproduce this.

**Quirk:** The Java formatters capture the default zone when the `Time` class
is first initialised. If anything uses `Time` before the agency zone is
installed, the static format and parse functions (every row of UTIL-078 whose
zone is "default", and UTIL-073 to UTIL-076) keep using the zone of the host
for the life of the process, whatever the agency zone is. This happens in
practice: in the recording `golden/wmata-5a-golden.txt` (sequence `golden-C`,
"Left terminal late" event) a scheduled departure of 11:55:00 in the agency
zone `America/New_York` was written by `timeStr` as `08:55:00 PDT`, the zone
of the recording host. In a production start-up of Core the formatters do
hold the agency zone, except when the explicit reload window of RUN-066
(`02-configuration-and-runtime.md`) is set: then they hold the host zone for
the life of the process (observed). A reimplementation SHOULD pass the agency zone
explicitly (giving `11:55:00 EDT` for that value) and does not need to
reproduce the host-zone text; a test that compares such text against Java
output must allow for it.

**Quirk:** The static formatters are shared between threads without locking,
and Java's `SimpleDateFormat` is not safe for concurrent use, so the Java
system can occasionally log a corrupted timestamp. Do not reproduce this.

**[UTIL-062]** (Core) A zone-bound Time object can be created in three ways,
and they differ in which zone its instance functions use.

| Created from | Zone for `getSecondsIntoDay`, `getMsecsIntoDay`, `getDayOfYear`, `getEpochTime` | Zone for `dateTimeStrMsecForTimezone`, `timeStrForTimezone`, `parseUsingTimezone` |
|---|---|---|
| The loaded configuration (`Core`'s Time object) | Time zone of the first agency; the default zone if there is no agency | The default zone |
| A zone name such as `America/Los_Angeles` | The named zone | The named zone |
| No zone name (null) | None: these functions fail | The default zone |

A zone name that the JVM does not recognise silently becomes GMT.
*Source: `utils/Time.java` constructors `Time(DbConfig)`, `Time(String)`.*

**Quirk:** The object created from no zone name has no calendar, so the
functions in the middle column throw a null-pointer error. It is created in
`api/data/ApiVehiclesDetails`, which calls only `timeStrForTimezone`, and in
`avl/AvlCsvWriter` when that is given no zone name.

#### Epoch time to time of day

**[UTIL-063]** (Core) `getSecondsIntoDay(epochTime)` MUST return
`hour × 3600 + minute × 60 + second` of the wall-clock time of `epochTime` in
the object's zone (hour is 0 to 23). The result is in 0 to 86 399 and
milliseconds are dropped. `getMsecsIntoDay(epochTime)` MUST return
`hour × 3 600 000 + minute × 60 000 + second × 1000 + millisecond` of the same
wall-clock time. *Source: `utils/Time.java` `getSecondsIntoDay()`,
`getMsecsIntoDay(Date)`.*

On a day with a daylight-saving transition the result is the wall-clock
reading, not the number of seconds elapsed since local midnight. In
`America/Los_Angeles` on 2024-03-10, the instant 10:30:00Z is 03:30:00 PDT and
gives 12 600, although only 2.5 hours have elapsed since midnight. On
2024-11-03 the instants 08:30:00Z (01:30 PDT) and 09:30:00Z (01:30 PST) both
give 5 400.

**Quirk:** GTFS defines a time of day as an offset from "noon minus 12 hours"
on the service day. On a transition day that agrees with the wall clock for
times after the transition, and differs from it by the size of the shift for
times between local midnight and the transition. TransitClock uses the wall
clock in both directions (UTIL-063 and UTIL-067), so on those two days of the
year schedule times before the transition are placed one hour away from where
GTFS puts them. A reimplementation MUST keep the two functions consistent
with each other and MAY keep this behavior.

**[UTIL-064]** (Extended) `getDayOfYear(date)` MUST return the day of the year
(1 for 1 January) of the wall-clock date in the object's zone.
*Source: `utils/Time.java` `getDayOfYear()`.*

**[UTIL-065]** (Core) `getStartOfDay(date, zone)` MUST return the epoch time
of 00:00:00.000 wall-clock time, in `zone`, on the calendar date that `date`
falls on in `zone`. `getStartOfDay(date)` does the same in the default zone.
*Source: `utils/Time.java` `getStartOfDay(Date, TimeZone)`,
`getStartOfDay(Date)`.*

#### Time of day to epoch time

**[UTIL-066]** (Core) Wherever this section sets wall-clock fields on a
calendar date and asks for the resulting instant, the result MUST follow these
rules, which are those of Java's lenient `GregorianCalendar`.

- Field values outside their normal range carry into the next larger field: a
  minute of −1 at hour 0 is 23:59 of the previous day; a month of 13 is
  January of the next year.
- A wall-clock time that does not exist because clocks jump forward is
  interpreted with the offset in force before the jump. In
  `America/Los_Angeles` on 2024-03-10, 02:30:00 becomes 10:30:00Z, the same
  instant as 03:30:00 PDT.
- A wall-clock time that occurs twice because clocks fall back is the later
  of the two instants (the standard-time one). In `America/Los_Angeles` on
  2024-11-03, 01:30:00 becomes 09:30:00Z.

*Source: `java.util.GregorianCalendar` as used by `utils/Time.java`; the two
transition rules were confirmed on JDK 21.*

**Porting note:** Go's `time.Date` documents that it may pick either instant
in both transition cases, and in practice picks differently from Java. Compute
the instant explicitly: find the zone offset just before and just after the
candidate, and apply the rules above.

**[UTIL-067]** (Core) `getEpochTime(secondsIntoDay, referenceTime)` converts a
time of day into an epoch time near a reference epoch time. This is the
function that the matcher, the arrival/departure generator and the prediction
generator use to place a scheduled time on the real time line. It MUST be
computed as:

1. Split `secondsIntoDay` using integer division that truncates toward zero
   and a remainder that takes the sign of the dividend:
   `seconds = secondsIntoDay % 60`, `minutesIntoDay = secondsIntoDay / 60`,
   `minutes = minutesIntoDay % 60`, `hoursIntoDay = minutesIntoDay / 60`,
   `hours = hoursIntoDay % 24`.
2. Take the calendar date of `referenceTime` in the object's zone. On that
   date set hour = `hours`, minute = `minutes`, second = `seconds`,
   millisecond = 0, and convert to an instant `t` using UTIL-066.
3. If `t > referenceTime + 20 hours` (72 000 000 ms), subtract 86 400 000 ms
   from `t`.
   Otherwise, if `t < referenceTime − 20 hours`, add 86 400 000 ms to `t`.
4. Return `t`.

Both comparisons are strict, and the adjustment is exactly 24 hours of
elapsed time, not one calendar day. *Source: `utils/Time.java`
`getEpochTime(int, Date)`, `getEpochTime(int, long)`.*

Consequences that callers rely on:

- The date information in a time of day above 24:00:00 is discarded: 25:00:00
  and 01:00:00 give the same result. Which day the result falls on is decided
  only by closeness to the reference time.
- For a time of day that is not negative the result is always within 20 hours
  of the reference time. When step 3
  moves the result across a daylight-saving transition, its wall-clock reading
  is one hour away from the requested time of day, because exactly 24 hours
  were added or subtracted.
- A negative time of day works because of the carry rule in UTIL-066: −60
  gives 23:59:00 of the day before the reference date (before step 3).

**Quirk:** The comment in the code explains that the window was originally 12
hours and was widened to 20 hours so that a block that started more than 12
hours ago is still placed on the correct day. The function therefore does not
pick the nearest occurrence of the time of day: with a reference of 21:00 and
a time of day of 01:00 it returns 01:00 of the same day, 20 hours in the past,
not 01:00 of the next day, 4 hours ahead. Copy this; block activity and
schedule adherence depend on it.

**[UTIL-068]** (Core) `getMsecsIntoDay(epochTime, referenceMsecsIntoDay)`
returns the time of day of `epochTime`, in milliseconds, shifted by a whole
day if that brings it closer to a reference time of day. The temporal matcher
uses it so that schedule adherence can be computed with one subtraction for
blocks that span midnight. With `t = getMsecsIntoDay(epochTime)` (UTIL-063)
and `ref = referenceMsecsIntoDay`, it MUST be computed as:

1. `delta = |ref − t|`.
2. If `|ref − (t − 86400000)| < delta`, return `t − 86400000` (a negative
   value: a time before midnight).
3. Otherwise, if `|ref − (t + 86400000)| < delta`, return `t + 86400000` (a
   value above 24 hours).
4. Otherwise return `t`.

Comparisons are strict, so a difference of exactly 12 hours leaves `t`
unchanged. *Source: `utils/Time.java` `getMsecsIntoDay(Date, long)`.*

**[UTIL-069]** (Core) `getTimeDifference(time1, time2)` takes two times of day
in seconds and MUST return `d = |time1 − time2|` when `d <= 43200`, and
`86400 − d` otherwise. *Source: `utils/Time.java` `getTimeDifference()`.*

**Quirk:** The inputs are not reduced modulo 24 hours, so two times more than
24 hours apart give a negative result (`getTimeDifference(100000, 0)` is
−13 600). Its only caller, `core/travelTimes/TravelTimeInfoMap`, passes trip
start times.

#### Time-of-day strings

**[UTIL-070]** (Core) `parseTimeOfDay(str)` converts `H:MM`, `HH:MM`,
`H:MM:SS` or `HH:MM:SS` (and longer hour fields) to seconds. It is used for
every GTFS `stop_times` and `frequencies` time. It MUST be computed as:

1. If the first character is `-`, remember that the result is negative and
   drop that character.
2. Find the first `:` and the last `:` in the remainder.
3. `hours` is the integer before the first colon.
4. If the first and last colon are different characters, `minutes` is the
   integer between them and `seconds` is the integer after the last colon.
   Otherwise `minutes` is the integer after the colon and `seconds` is 0.
5. The result is `hours × 3600 + minutes × 60 + seconds`, negated if step 1
   found a `-`.

Each integer is parsed as a base-10 32-bit integer with an optional leading
`+` or `-` and no surrounding whitespace. No field is range-checked: hours may
exceed 23 (GTFS times after midnight such as `28:15:00`), and minutes or
seconds of 60 or more are accepted and simply multiplied.
*Source: `utils/Time.java` `parseTimeOfDay()`.*

Errors: a field that is not an integer (including an empty field, embedded
spaces, or a string with three or more colons) raises a number-format error.
An empty string, or a string with no colon, raises an index-out-of-range
error, which is a different error type. `04-gtfs-import.md` states how the
GTFS readers react to each.

**[UTIL-071]** (Core) `timeOfDayStr(secInDay)` MUST render a time of day as
`HH:MM:SS`:

1. If `secInDay` is negative, emit `-` and continue with its absolute value.
2. `hours = secInDay / 3600`, `minutes = (secInDay % 3600) / 60`,
   `seconds = secInDay % 60`.
3. Emit hours, `:`, minutes, `:`, seconds, each padded with one leading zero
   when below 10.

Hours are not reduced modulo 24, so 101 700 renders as `28:15:00` and values
of 100 hours or more render with three hour digits. A null argument gives
null. `timeOfDayShortStr(secInDay)` is the same without the `:` and seconds;
seconds are truncated, not rounded. *Source: `utils/Time.java`
`timeOfDayStr()`, `timeOfDayShortStr()`.*

`timeOfDayStr` appears in REST API responses (trip, block and schedule times)
and in generated GTFS `stop_times.txt` files.

**[UTIL-072]** (Legacy) `timeOfDayAmPmStr` has no caller and MAY be omitted.
For the record, it renders 12:00:00 as `12:00AM` and 00:30:00 as `00:30AM`.
*Source: `utils/Time.java` `timeOfDayAmPmStr()`.*

#### Parsing dates and date-times

**[UTIL-073]** (Core) `Time.parse(str)` converts a date-time string to an
epoch time. It is used for the time column of AVL CSV files when the value
contains a `:` (otherwise the value is an epoch time in milliseconds; see
`05-avl-ingestion.md`), for playback start and end times, and for cache-reload
start and end times. It MUST try the following formats in order and return
the result of the first that matches.

| Order | Format | Example |
|---|---|---|
| 1 | `MM-dd-yyyy HH:mm:ss.SSS z` | `11-23-2013 23:55:00.123 PST` |
| 2 | `MM-dd-yyyy HH:mm:ss.SSS` | `11-23-2013 23:55:00.123` |
| 3 | `MM-dd-yyyy HH:mm:ss z` | `11-23-2013 23:55:00 PST` |
| 4 | `MM-dd-yyyy HH:mm:ss` | `11-23-2013 23:55:00` |
| 5 | `MM-dd-yyyy HH:mm` | `11-23-2013 23:55` |
| 6 | `MM-dd-yyyy` | `11-23-2013` |

`MM` is the month, `dd` the day of the month, `yyyy` the year, `HH` the hour
(0 to 23), `mm` the minute, `ss` the second, `SSS` the millisecond and `z` a
time zone. A string without a zone is interpreted in the default zone. If no
format matches, the function raises a parse error (but see UTIL-075).
*Source: `utils/Time.java` `parse()`.*

**[UTIL-074]** (Core) Matching a string against one of the formats of UTIL-073
MUST follow these rules, which are those of Java's lenient
`SimpleDateFormat`.

1. Matching starts at the first character. A format matches when all of its
   fields have been read; any characters left over in the string are ignored.
2. Each numeric field is one or more decimal digits, as many as are present.
   Leading zeros are optional (`1-2-2024 3:04:05` is valid). Whitespace before
   a numeric field or a zone field is skipped.
3. The separators `-`, a single space, `:` and `.` must each match exactly.
4. Numeric fields are not range-checked. The fields are combined using the
   carry rule of UTIL-066, so `13-45-2020 25:61:61` is 2021-02-15 02:02:01.
5. The year is taken literally: `11-23-13` is the year 13, not 2013.
6. `SSS` is an integer count of milliseconds, not a decimal fraction of a
   second: `.5` adds 5 ms and `.1234` adds 1 234 ms.
7. The zone field accepts a zone abbreviation or full zone name known to the
   JVM (for example `PST`, `PDT`, `EST`, `UTC`, `GMT`), the form `GMT+hh:mm`
   or `GMT-hh:mm`, and the RFC 822 form `+hhmm` or `-hhmm`. A daylight
   abbreviation such as `PDT` selects the daylight offset whatever the date.

*Source: `java.text.SimpleDateFormat` as used by `utils/Time.java` `parse()`;
the examples were confirmed on JDK 21.*

**Unverified:** The complete set of zone names accepted by rule 7, and how an
ambiguous abbreviation is resolved, depends on the JVM (open question 2).

**Quirk:** Because leftover characters are ignored and a failed zone match
falls through to the next format, several plausible inputs are accepted with
the wrong meaning and no error:

| Input | Result |
|---|---|
| `11-23-2013 23:55:00 Z` | Format 4: the `Z` is ignored and the time is taken in the default zone |
| `11-23-2013 23:55:00 America/Los_Angeles` | Format 4: the zone ID is ignored and the time is taken in the default zone |
| `11-23-2013T23:55:00` | Format 6: midnight on 23 November 2013; the time is ignored |
| `2013-11-23 23:55:00` | Format 4: month 2013, day 11, year 23, which is a date in the second century |

A reimplementation MUST accept every input that Java accepts with the correct
meaning. It SHOULD reject the inputs in this table instead of copying the
wrong result.

**[UTIL-075]** (Legacy) When none of the six formats matches, the Java code
makes a last attempt with the JVM's default short date-time format for its
locale. On JDK 21 with a US English locale that is `M/d/yy, h:mm a` with a
narrow no-break space (U+202F) before `AM` or `PM`, and a string typed with
an ordinary space does not match. A reimplementation MAY omit this attempt
and raise the parse error directly. *Source: `utils/Time.java` `parse()`,
last statement.*

**[UTIL-076]** (Extended) `Time.parseDate(str)` converts a date string to the
epoch time of midnight on that date in the default zone. It is used for the
date arguments of batch programs (`UpdateTravelTimes`, `ScheduleGenerator`)
and report queries. It MUST try `M/d/yy` (the short date format of a US
English locale) and then `MM-dd-yy`, using rules 1 to 4 of UTIL-074, and
raise a parse error if neither matches. The year is interpreted as follows:
a year written with exactly two digits is placed in the 100-year window that
starts 80 years before the moment the process started; a year written with
any other number of digits is taken literally. So in a process started in
2026, `1/15/24` and `1-15-2024` are both 15 January 2024, and `1-15-50` is
15 January 1950. *Source: `utils/Time.java` `parseDate()`.*

**Quirk:** An ISO date such as `2024-01-15` fails `M/d/yy` and then matches
`MM-dd-yy` leniently as month 2024, day 1, year 15. The two-digit year 15 is
2015 (in a process started in 2026), and month 2024 of 2015 is carried
forward 2023 months from January 2015, so the result is 1 August 2183 with no
error. Likewise `2016-06-20` gives 6 December 2187. A reimplementation SHOULD
reject such input.

**[UTIL-077]** (Legacy) `parseUsingTimezone(str)` parses `MM-dd-yyyy` with the
rules of UTIL-074 in the zone given by the third column of UTIL-062. Its only
caller is `custom/mbta/GenerateMbtaBlockInfo`. *Source: `utils/Time.java`
`parseUsingTimezone()`.*

#### Formatting dates and date-times

**[UTIL-078]** (Core) The formatting functions MUST produce these layouts.
`MM`, `dd`, `HH`, `mm` and `ss` are two digits with a leading zero, `yyyy` is
four digits, `SSS` is three digits, and `z` is the short name of the zone at
that instant (for example `PST` in winter and `PDT` in summer). The example
column shows epoch time 1 705 280 523 456 (2024-01-15T01:02:03.456Z) when the
zone is UTC.

| Function | Layout | Zone | Example |
|---|---|---|---|
| `dateStr` | `MM-dd-yyyy` | default | `01-15-2024` |
| `dateTimeStr` | `MM-dd-yyyy HH:mm:ss z` | default | `01-15-2024 01:02:03 UTC` |
| `dateTimeStrMsec` | `MM-dd-yyyy HH:mm:ss.SSS z` | default | `01-15-2024 01:02:03.456 UTC` |
| `timeStr` | `HH:mm:ss z` | default | `01:02:03 UTC` |
| `timeStrNoTimeZone` | `HH:mm:ss` | default | `01:02:03` |
| `timeStrMsec` | `HH:mm:ss.SSS z` | default | `01:02:03.456 UTC` |
| `timeStrMsecNoTimeZone` | `HH:mm:ss.SSS` | default | `01:02:03.456` |
| `dateTimeStrMsecForTimezone` (instance) | `MM-dd-yyyy HH:mm:ss.SSS z` | UTIL-062, third column | `01-15-2024 01:02:03.456 UTC` |
| `timeStrForTimezone` (instance) | `HH:mm:ss` | UTIL-062, third column | `01:02:03` |
| `httpDate` | `EEE, dd MMM yyyy HH:mm:ss z` with English day and month abbreviations | always GMT | `Mon, 15 Jan 2024 01:02:03 GMT` |

*Source: `utils/Time.java` static `DateFormat` fields and the functions named
in the table.*

**Unverified:** For a zone whose zone-database abbreviation is numeric, the
text Java prints for `z` is the JVM's own short name (open question 1).

Most of these appear only in log messages and in the `toString()` text of
data objects. The ones that reach clients or files are `timeStrForTimezone`
(REST API vehicle details, AVL CSV files), `dateTimeStrMsecForTimezone` (AVL
CSV files), `dateStr` and `timeStrNoTimeZone` (web pages), and `httpDate`
(the `If-Modified-Since` request header when checking for a new GTFS file).

**[UTIL-079]** (Extended) `Time.sleep(msec)` MUST pause the calling thread for
`msec` milliseconds and return early, without an error, if the thread is
interrupted. *Source: `utils/Time.java` `sleep()`.*

### 3.5 Clocks and timers

**[UTIL-110]** (Core) The system MUST obtain "now" through a clock abstraction
with one operation, `get()`, that returns an epoch time in milliseconds. Two
implementations exist: the real clock, which returns the operating system's
current time, and a settable clock, which returns the value most recently
stored in it (0 if created without a value). `Core` starts with the real
clock. `Core.setSystemTime(t)` replaces the current clock with a new settable
clock holding `t`; from then on `Core.getSystemTime()` returns `t` until the
next call. The playback and batch AVL modules call `setSystemTime` with the
time of each AVL report they replay (see `05-avl-ingestion.md`).
*Source: `utils/SystemTime.java`, `SystemCurrentTime.java`,
`SettableSystemTime.java`; `applications/Core.java` `getSystemTime()`,
`setSystemTime()`.*

**Quirk:** Once `setSystemTime` has been called there is no way back to the
real clock. Every component that reads the Core system time, including the
prediction cache (`core/dataCache/PredictionDataCache`;
`08-prediction-generation.md`, prediction cache), therefore follows playback
time. Some places inside Core read the host clock directly instead; each is
stated where it is specified (for example AVL-040, MATCH-357 and the
monitors of `14-operations-and-tooling.md`), and E2E-016 gives the general
rule. The only components that create a clock object of their own are in the
REST API process, where there is no `Core`: the GTFS-realtime feed cache
(`api/gtfsRealtime/DataCache`) and the two feed builders (`GtfsRtTripFeed`,
`GtfsRtVehicleFeed`); see `12-realtime-feeds-and-commands.md`.

**[UTIL-111]** (Extended) An interval timer measures elapsed time from its
creation, or from its last reset, using a monotonic clock. `elapsedMsec()`
returns whole milliseconds, truncated. *Source: `utils/IntervalTimer.java`.*

**Porting note:** Its text form is the elapsed time in milliseconds truncated
to whole microseconds, written with up to three decimals and no trailing
zeros (`12`, `0.5`, `123.457`). It only appears in log messages.

**[UTIL-113]** (Extended) A playback interval timer measures elapsed time
using the system time of UTIL-110 instead of a monotonic clock, so that
timeouts behave correctly during playback. `elapsedMsec()` MUST return the
absolute value of the difference between the current system time and the
time at creation or last reset, because the system time can move backwards
between playback runs. *Source: `utils/PlaybackIntervalTimer.java`.*

**[UTIL-114]** (Extended) `TimeZoneSetter.setTimezone()` MUST set the default
zone to the zone named by `transitclock.core.timezone` when that parameter is
set, and do nothing when it is not. Its only caller is the batch program
`AvlReportsFromDbToCsv`. *Source: `utils/TimeZoneSetter.java`.*

### 3.6 Numeric helpers (`MathUtils`)

**[UTIL-120]** (Core) `round(v, precision)` rounds a 64-bit float to
`precision` decimal places, half away from zero. It is applied to every
latitude and longitude in REST API responses (5 places) and to several other
API and AVL values. It MUST be computed as:

1. If `v` is NaN, return NaN.
2. `scaled = v × 10^precision`, where `10^precision` is an exact 64-bit
   integer converted to float (`precision` is 0 to 18).
3. If `scaled` is below −9 223 372 036 854 775 808 or above
   9 223 372 036 854 775 807, return `v` unchanged.
4. `n` = `scaled − 0.5` if `v < 0`, otherwise `scaled + 0.5`, truncated toward
   zero to a 64-bit integer.
5. Return `n / 10^precision` as a 64-bit float.

*Source: `utils/MathUtils.java` `round()`.*

**Porting note:** The multiplication in step 2 happens in binary floating
point, so the result is "half away from zero" on the product, not on the
decimal text of the input: `round(1.005, 2)` is 1.0 because 1.005 × 100 is
100.49999999999999. Use the same sequence of float operations; do not go
through a decimal library or `math.Round` on a differently scaled value.

**[UTIL-121]** (Extended) The collection helpers operate on a list of 64-bit
floats and are used only for metrics published by
`monitoring/CloudwatchService`.

| Function | Result | Empty list |
|---|---|---|
| `sum` | sum of the values, added in list order starting from 0.0 | 0.0 |
| `average` | `sum / count` | NaN (0.0 / 0) |
| `min` | the smallest value, starting from the largest finite float64 | error "No items in list" |
| `max` | the largest value, **starting from 0.0** | error "No items in list" |

*Source: `utils/MathUtils.java` `sum()`, `average()`, `min()`, `max()`.*

**Quirk:** `max` of a list in which every value is negative returns 0.0. The
existing test `maxIsFlooredAtZeroForAllNegativeInputs` documents this. The
metrics it is used for are never negative, so a reimplementation may fix it.

### 3.7 String helpers (`StringUtils`)

**[UTIL-130]** (Extended) `padWithBlanks(s, width)` MUST return null for a
null `s`; `s` unchanged when its length is at least `width`; and otherwise
`s` preceded by enough spaces to make it `width` characters long. Padding is
on the left. The GTFS `stop_times.txt` writers use it to align columns (see
`04-gtfs-import.md`, writers). *Source: `utils/StringUtils.java`
`padWithBlanks()`.*

**[UTIL-131]** (Extended) `paddedName(name)` produces a sort key in which the
first run of digits in `name` is left-padded with zeros to 8 digits:

1. Find the first character that is a decimal digit. If there is none, return
   `name` unchanged.
2. Count the consecutive digits starting there (`k`).
3. Return the text before the digits, then `8 − k` zeros (none if `k >= 8`),
   then the rest of `name` starting at the first digit.

Only the first run of digits is padded. `db/structs/Route` uses it to order
routes by name. *Source: `utils/StringUtils.java` `paddedName()`.*

**[UTIL-132]** (Extended) `sortIdsNumerically(ids)` MUST sort the list in
place by comparing `paddedName` of each element as plain strings (by code
unit, case-sensitive), using a stable sort, so that elements with equal keys
keep their original relative order. It orders the identifier lists returned by
the REST API (see `11-rest-api.md`). *Source: `utils/StringUtils.java`
`sortIdsNumerically()`.*

### 3.8 Merging ordered lists (`OrderedCollection`)

A route direction can be served by several trip patterns, each with its own
ordered list of stop identifiers. `OrderedCollection` merges those lists into
one ordered stop list for the direction (see `01-domain-model-and-schema.md`,
Route, ordered stops).

**[UTIL-140]** (Extended) An ordered collection holds one list of strings,
initially empty. `addOriginal(items)` appends `items` to the list.
`add(listOfLists)` MUST sort `listOfLists` by descending length with a stable
sort (lists of equal length keep the order in which they were given), and
then merge each list into the collection in that order using UTIL-141.
*Source: `utils/OrderedCollection.java` `addOriginal()`,
`add(List<List<String>>)`.*

**[UTIL-141]** (Extended) Merging a list `newList` into the collection's list
`L` MUST proceed as follows.

```
pending  = empty list
insertAt = 0
for each item in newList, in order:
    idx = smallest index i >= insertAt with L[i] == item, or none
    if idx exists:
        if pending is not empty:
            insert the pending items into L at position insertAt, in order
            insertAt = insertAt + length(pending)
            pending  = empty list
        else:
            insertAt = idx + 1
    else:
        append item to pending
insert the pending items into L at position insertAt, in order
```

*Source: `utils/OrderedCollection.java` `add(Collection<String>)`,
`indexWhereItemExists()`.*

Three properties of this algorithm are not obvious and MUST be preserved,
because the published stop order depends on them:

- New items are inserted immediately after the previous matched item, not
  immediately before the next matched item. Merging `[1, x, 4]` into
  `[1, 2, 3, 4]` gives `[1, x, 2, 3, 4]`.
- After pending items are inserted, `insertAt` points at the element that
  followed the insertion point before the insertion. It is not moved past the
  item that triggered the insertion.
- The search for an existing item never looks before `insertAt`, so an item
  that appears a second time in `newList` (a route that loops back) is treated
  as new and added again.

### 3.9 Small collection and factory helpers

**[UTIL-150]** (Core) Wherever the Java code uses a `MapKey` (a composite map
key of two to four values), the reimplementation MUST use a key with the same
equality: two keys are equal when they are of the same key type and all four
positions are equal, where unused positions are null and a null equals only
another null. A two-value key therefore equals a three-value key of the same
type whose third value is null. *Source: `utils/MapKey.java` `equals()`,
`hashCode()`.*

**[UTIL-151]** (Core) The vehicle cache maps that are keyed by a string that
can be absent (`core/dataCache/VehicleDataCache`) MUST treat an absent key
and the empty string as the same key. *Source:
`utils/ConcurrentHashMapNullKeyOk.java` `modKey()`.*

**[UTIL-152]** (Core) Where a configuration parameter names the
implementation of a pluggable component (prediction generator, headway
generator, caches and so on; each is specified in its own section), creating
the component MUST behave as follows: the named implementation is created
with no arguments; if the name is unknown, the implementation cannot be
created, or it is not of the expected kind, an error is logged and no
component is returned. The Java code returns null in that case and does not
stop the process at that point. *Source: `utils/ClassInstantiator.java`
`instantiate()`.*

### 3.10 Encryption of stored passwords (`Encryption`)

The table of web agencies stores each agency's database password encrypted
(column `dbEncryptedPassword`; see `01-domain-model-and-schema.md`,
WebAgency). The values are produced by the Jasypt library's
`BasicTextEncryptor`. A reimplementation has to read values written by the
Java system.

**[UTIL-160]** (Extended) `encrypt(plaintext)` MUST produce a value that the
procedure of UTIL-161 decrypts, as follows:

1. Take the password from `transitclock.db.encryptionPassword` and convert it
   to bytes, one byte per character. The password must be ASCII.
2. Generate a random 8-byte salt.
3. Compute `D = MD5(password bytes ‖ salt)`, then replace `D` with `MD5(D)`
   999 more times (1 000 MD5 applications in total).
4. The DES key is bytes 0 to 7 of `D`; the initialisation vector is bytes 8
   to 15 of `D`.
5. Encrypt the UTF-8 bytes of `plaintext` with DES in CBC mode with PKCS#5
   padding.
6. Return the standard Base64 encoding, with `=` padding and no line breaks,
   of the salt followed by the ciphertext.

Because the salt is random, encrypting the same plaintext twice gives
different results. A null plaintext gives null. This scheme is
"PBEWithMD5AndDES" (PKCS#5 version 1.5, PBES1). *Source:
`utils/Encryption.java` `encrypt()`; Jasypt 1.9.2 `BasicTextEncryptor`.*

**[UTIL-161]** (Extended) `decrypt(encrypted)` MUST Base64-decode the value,
take the first 8 bytes as the salt, derive the key and initialisation vector
as in steps 1, 3 and 4 of UTIL-160, decrypt the remaining bytes with DES-CBC,
remove the PKCS#5 padding, and return the result as a UTF-8 string. If the
value cannot be decoded or the padding is invalid (a tampered or truncated
value, or the wrong password), it MUST log an error and fail with an error. A
null value gives null.
*Source: `utils/Encryption.java` `decrypt()`.*

**Security note.** The logged error MUST NOT contain the encrypted string, the
decrypted text or the password. It SHOULD name the record that the value came
from.

**[UTIL-162]** (Extended) The password is read once, the first time
`encrypt` or `decrypt` is called in a process. *Source:
`utils/Encryption.java` `getEncryptor()`.*

**Quirk:** DES with an MD5-derived key is obsolete. With a wrong password, decryption usually fails on the
padding check, but about once in 256 attempts it returns garbage without an
error. A reimplementation MUST be able to decrypt existing values. It MAY
store new values with a stronger scheme, provided it can tell the two apart.

### 3.11 E-mail (`EmailSender`)

E-mail is sent in two situations: when a monitor changes state (see
`14-operations-and-tooling.md`, monitoring) and when the GTFS-updated module
has downloaded a new GTFS file (see `04-gtfs-import.md`).

**[UTIL-170]** (Extended) The mail settings MUST be read from the Java
properties file named by `transitclock.utils.emailConfigFile`. All properties
in the file are passed to the mail library, so the standard SMTP properties
apply (`mail.smtp.host`, `mail.smtp.port`, `mail.smtp.auth`,
`mail.smtp.starttls.enable`, `mail.from` and so on). The code itself reads
two: `mail.smtp.user` and `mail.smtp.password`, which are the credentials
offered to the SMTP server. If the file cannot be read, an error is logged
and the sender is created with no settings. *Source: `utils/EmailSender.java`
constructor, `getProperties()`.*

**[UTIL-171]** (Extended) `send(recipients, subject, body)` MUST send one
plain-text message. `recipients` is a comma-separated list of addresses, all
placed in the `To` header. No `From` address is set by the code; it comes
from the properties file or the mail library's default. On success the
recipients, subject and body are logged at info level. On any mail error the
failure is logged at error level with the email marker, including the agency
identifier, the error message, the subject and the body; the error is not
propagated to the caller and the message is not retried. *Source:
`utils/EmailSender.java` `send()`.*

**Unverified:** No sample settings file is checked in, so the `From` address
and the transport security used in deployments are not known (open
question 4).

**Quirk:** The mail session is the mail library's process-wide default
session, so the settings read by the first `EmailSender` created in a process
are the ones every later instance uses. In the failure log message the
parameter name and the file name are printed in each other's places.

### 3.12 Map offset for China (`ChinaGpsOffset`)

Maps published in China use the GCJ-02 datum, which is offset from WGS 84 by
up to several hundred metres. This class converts between the two so that
points line up with such maps.

**[UTIL-180]** (Legacy) `outOfChina(lat, lon)` MUST return true when
`lon < 72.004` or `lon > 137.8347` or `lat < 0.8293` or `lat > 55.8271`, and
false otherwise. *Source: `utils/ChinaGpsOffset.java` `outOfChina()`.*

**[UTIL-181]** (Legacy) `transform(lat, lon)` converts WGS 84 to GCJ-02. If
`outOfChina(lat, lon)` it MUST return the input unchanged. Otherwise, with
`a = 6378245.0` and `ee = 0.00669342162296594323`:

```
x = lon − 105.0;  y = lat − 35.0

tLat = −100 + 2x + 3y + 0.2y² + 0.1xy + 0.2·sqrt(|x|)
       + (20·sin(6πx) + 20·sin(2πx)) · 2/3
       + (20·sin(πy)  + 40·sin(πy/3)) · 2/3
       + (160·sin(πy/12) + 320·sin(πy/30)) · 2/3

tLon = 300 + x + 2y + 0.1x² + 0.1xy + 0.1·sqrt(|x|)
       + (20·sin(6πx) + 20·sin(2πx)) · 2/3
       + (20·sin(πx)  + 40·sin(πx/3)) · 2/3
       + (150·sin(πx/12) + 300·sin(πx/30)) · 2/3

radLat = lat / 180 · π
magic  = 1 − ee · sin²(radLat)
dLat   = (tLat · 180) / ((a · (1 − ee)) / (magic · sqrt(magic)) · π)
dLon   = (tLon · 180) / (a / sqrt(magic) · cos(radLat) · π)

result = (lat + dLat, lon + dLon)
```

*Source: `utils/ChinaGpsOffset.java` `transform()`, `transformLat()`,
`transformLon()`.*

**[UTIL-182]** (Legacy) `transformBack(marsLat, marsLon)` converts GCJ-02 to
WGS 84 by three rounds of fixed-point iteration. Starting with the estimate
`e = (marsLat, marsLon)`, repeat exactly three times:
`t = transform(e)`; `e = (marsLat − (t.lat − e.lat), marsLon − (t.lon − e.lon))`.
Return `e`. *Source: `utils/ChinaGpsOffset.java` `transformBack()`.*

**Quirk:** The REST API passes every location it outputs (stops, vehicle
positions, shape points) through `transform` unconditionally
(`api/data/ApiTransientLocation`). The bounding box of UTIL-180 is a plain
rectangle that also covers Korea, most of Japan, most of India, and
South-East Asia down to Singapore. An agency in any of those places gets
coordinates in API responses that are shifted by hundreds of metres. A
reimplementation should make the transform opt-in; see `11-rest-api.md`,
locations.

### 3.13 File download and archive helpers

**[UTIL-190]** (Extended) An HTTP file download is created from a URL and a
directory. The local file name MUST be the directory, a `/` if the directory
does not already end with one, and the part of the URL after its last `/`
(query string included). If the URL contains no `/`, the name `DEFAULT_FILE`
is used and an error is logged. The caller can add request headers before
starting the download. *Source: `utils/HttpGetFile.java` constructor,
`getFileNameFromUrl()`, `addRequestHeader()`.*

**[UTIL-191]** (Extended) `getFile()` MUST perform these steps and return an
HTTP status code.

1. Send a GET request for the URL with the caller's headers and the extra
   header `User-Agency: Transitime`.
2. If the response status is not 200, return it without writing anything.
3. Let `remote` be the response's `Last-Modified` time as an epoch time, or 0
   if the header is absent. If the local file exists with a modification
   time greater than 0, and `remote` is earlier than that modification time,
   return 304 without reading the body.
4. Otherwise create the directory if needed, write the response body to the
   local file (replacing it), and set the file's modification time to
   `remote`.
5. If the number of bytes written differs from the `Content-Length` header,
   log an error. Return the response status.

A network or file error is raised to the caller. No connect or read timeout
is set. *Source: `utils/HttpGetFile.java` `getFile()`.*

**Quirk:** The header name `User-Agency` is a misspelling of `User-Agent`;
the request actually carries the Java runtime's default user agent. When the
server sends no `Last-Modified` header, a file downloaded by this code gets a
modification time of 0 and is downloaded again on every call, while a local
file placed there by other means is never replaced. When the server sends no
`Content-Length`, step 5 logs a false error.

**Porting note:** Redirect handling is the Java runtime's default: a redirect
that stays on the same protocol is followed; one from `http` to `https` is
not, and `getFile()` returns its 3xx status without writing a file (observed).
A reimplementation MAY follow it.

**[UTIL-192]** (Extended) `Zip.unzip(zipFile, subDirectory)` extracts a zip
archive and returns the name of the directory it extracted into, or null
after logging an error if anything fails. The target directory is the
directory containing `zipFile` when `subDirectory` is null; `subDirectory`
itself when it starts with `/`; and otherwise the directory containing
`zipFile` followed by `/` and `subDirectory`. Each entry is written to the
target directory under its entry name, creating parent directories and
replacing existing files. `applications/GtfsFileProcessor` uses it to unpack
a GTFS feed. *Source: `utils/Zip.java` `unzip()`.*

**Quirk:** Entry names are not checked, so an entry named `../x` is written
outside the target directory; a reimplementation MUST reject such entries. A
directory entry in the archive is written as an empty regular file, after
which extracting any file inside that directory fails and the whole call
returns null; in effect only flat archives, or archives without explicit
directory entries, can be extracted (observed). A `zipFile` name without a
directory part (`z.zip`) extracts into a directory literally named `null`
(`null/<subDirectory>` with a relative `subDirectory`); with no
`subDirectory` the call then returns null although it succeeded, and the
feed importer's clean-up of the extracted `.txt` files fails and deletes
nothing. A reimplementation SHOULD use the current directory instead. A file that is
not a zip archive yields no entries and no error: the directory name is
returned, and the caller goes on with whatever files the directory already
holds (observed). A reimplementation SHOULD treat such a file as an error.

**[UTIL-193]** (Extended) `Zip.zip(inputDirectory, subDirectory,
outputFileName)` MUST create the archive
`inputDirectory/subDirectory/outputFileName` containing every regular file
found recursively under `inputDirectory/subDirectory`, each stored under its
path relative to `inputDirectory` with `/` separators. The archive itself is
skipped if it is found among the files. It returns the archive's full name,
or null after logging an error. `Gzip.compress(fileName)` MUST write a gzip
copy named `fileName` + `.gz`, delete the original and return the new name,
or return null after logging an error. `Gzip.isGzipFile(file)` is true when
the file name ends with `.gz`. Both are used by `maintenance/ArchiveOldFiles`
(see `14-operations-and-tooling.md`). *Source: `utils/Zip.java` `zip()`,
`addFileOrDir()`; `utils/Gzip.java` `compress()`, `isGzipFile()`.*

### 3.14 Threading helpers

Go replaces Java threads and executors with goroutines and channels. The
requirements below state the contract each helper provides so that the
replacement keeps it.

**[UTIL-200]** (Extended) A bounded executor limits the number of submitted
tasks that have not yet finished, counting both tasks that are running and
tasks waiting for a worker. It is created with a worker pool and a limit N.
Submitting a task when N tasks are unfinished MUST block the submitting
thread until one finishes; nothing is discarded. If the submitting thread is
interrupted while blocked, the submission fails and the task is not run. If
the worker pool refuses the task (it has been shut down), an error is logged
and the task is dropped. *Source: `utils/threading/BoundedExecutor.java`
constructor, `execute()`.*

This is the back-pressure policy of the JMS, SQS and agency-specific AVL
readers: when processing falls behind, the reader stops reading. The main AVL
queue (`AvlExecutor`) uses a different policy: when it is full, the new report
is rejected and logged, and the reports already waiting are kept (AVL-022 and
AVL-026 in `05-avl-ingestion.md`).

**[UTIL-201]** (Extended) A task run by a bounded executor that fails with
any error MUST NOT terminate its worker. The error is logged at error level,
logged again with the email marker and the agency identifier, and the task's
slot is released. An out-of-memory error additionally terminates the process
as in UTIL-205. *Source: `utils/threading/BoundedExecutor.java` `execute()`
inner `run()`.*

**[UTIL-203]** (Core) Every long-lived thread MUST have a name of the form
`<base>-<n>`, where `<base>` is supplied by the creator and `<n>` counts from
1 separately for each base name within the process. The default base name is
`UnnamedThread`. A module's thread uses the module's simple class name as the
base (`PredictionAccuracyModule-1`). The name appears in every log line the
thread writes (see section 3.10 of `02-configuration-and-runtime.md`).
*Source: `utils/threading/NamedThread.java` `threadNameWithCounter()`;
`NamedThreadFactory.java`; `modules/Module.java` `start()`.*

**[UTIL-204]** (Core) When the code running in a named thread fails with an
error that it does not handle itself, the following MUST happen: a line
`Throwable "<message>" occurred at <date>` and the stack trace are written to
standard error; the error is logged at error level with the email marker,
naming the thread and the agency identifier; and that thread ends. The
process keeps running and the failed work is not run again. A module whose
`run` method fails this way therefore stops permanently while the rest of the
system continues. *Source: `utils/threading/NamedThread.java` `run()`.*

**[UTIL-205]** (Core) When the unhandled error is an out-of-memory error, the
process MUST log it (without the email marker in a named thread, because
sending mail while out of memory was found to hang) and then exit
immediately with exit status 255 (`System.exit(-1)`), so that a supervisor
can restart it. *Source: `utils/threading/NamedThread.java` `run()`;
`BoundedExecutor.java`.*

**[UTIL-207]** (Extended) `Timer.get()` returns a new scheduler backed by one
named thread (base name `org.transitclock.utils.Timer`). A repeating task
that fails is not run again, but other tasks on the scheduler continue; a
slow task delays, but does not cancel, the tasks behind it. Its one user is the
periodic re-registration of the service interfaces (see
`10-service-interfaces.md`). *Source: `utils/Timer.java` `get()`.*

### 3.15 CSV reading and writing

Every GTFS file reader, every GTFS supplemental file reader and the AVL CSV
reader is a subclass of `CsvBaseReader`, and every row object is a subclass
of `CsvBase`. The parsing itself is done by Apache Commons CSV 1.1 with its
`DEFAULT` format, a header taken from the file, and `-` as the comment
marker. The requirements below describe the combined behavior.

#### Reading a file

**[UTIL-220]** (Core) A reader is created from a directory name and a file
name (joined with `/`), a flag saying whether the file is required, and a
flag saying whether it is a supplemental file; or from a full file name
alone, in which case the file is required and not supplemental. The file
MUST be decoded as UTF-8; bytes that are not valid UTF-8 are replaced by
U+FFFD and are not an error. If the first decoded character is the byte-order
mark U+FEFF, it is discarded. *Source: `utils/csv/CsvBaseReader.java`
constructors, `parse()`.*

**Porting note:** Go passes invalid bytes through unchanged, and PostgreSQL then
rejects the text and with it the whole import. Replace them when reading, for
example with `strings.ToValidUTF8(s, "\uFFFD")`. For a run of several invalid
bytes that function writes one U+FFFD where Java may write several; the
difference need not be copied.

**[UTIL-221]** (Core) The file MUST be split into records and fields as
follows.

- A record ends at a line feed, a carriage return, or a carriage return
  followed by a line feed. The last record does not need a terminator.
- Fields are separated by `,`.
- A field whose first character is `"` is quoted: it extends to the next `"`
  that is not doubled, may contain commas and line breaks, and a doubled `""`
  inside it stands for one `"`. Whitespace between the closing quote and the
  next separator is ignored.
- In a field that does not start with `"`, a `"` is an ordinary character.
  Leading and trailing spaces are part of the field at this stage (they are
  removed later, by UTIL-227), so ` "x"` is the five-character value
  space-quote-x-quote.
- An empty line is skipped. A line that contains only spaces is not empty: it
  is a record with one field.
- A line whose first character is `-` is a comment and is skipped.

*Source: `utils/csv/CsvBaseReader.java` `parse()`
(`CSVFormat.DEFAULT.withHeader().withCommentMarker('-')`); behavior confirmed
against Commons CSV 1.1.*

**Quirk:** The comment rule applies to data lines too. Any row whose first
field is unquoted and starts with a minus sign is silently dropped. GTFS does
not fix the order of columns, so a `stops.txt` or `shapes.txt` whose first
column is a latitude in the southern hemisphere or a longitude in the western
hemisphere loses every such row, with no log message. The code comment says
the marker was chosen so that lines can be commented out with `--`. A
reimplementation SHOULD treat only lines starting with `--` as comments, or
at least log dropped lines, and must note the change as a deliberate
difference.

**[UTIL-222]** (Core) The first record that is not skipped is the header. Its
fields are the column names. Column names are matched exactly: they are
case-sensitive and are not trimmed, so a header field ` stop_id` with a
leading space does not provide the column `stop_id`. Two columns with the
same name (including two columns with an empty name) are a fatal error for
the file (UTIL-226). A file with no records at all has no columns and no
rows. *Source: Commons CSV 1.1 header handling as used by
`utils/csv/CsvBaseReader.java` `parse()`.*

**[UTIL-223]** (Core) Records after the header are numbered from 1. Skipped
empty lines and comment lines are not counted, and a quoted field that spans
several lines belongs to one record. This record number, not the physical
line number, is what a row object reports as its "line number" and what
error messages print. *Source: `utils/csv/CsvBase.java` constructor
(`record.getRecordNumber()`); `CsvBaseReader.java` `parse()`.*

**[UTIL-224]** (Core) A data record may have fewer or more fields than the
header. A column whose position is beyond the end of a short record is
treated, for that record, exactly like a column that is missing from the
file (UTIL-227). Fields beyond the last header column are ignored.
*Source: `utils/csv/CsvBase.java` `getValue()` (`record.isSet(name)`).*

**[UTIL-225]** (Core) For each data record the reader calls the file-specific
handler, which returns a row object or nothing.

- A returned object is appended to the result list. Results are in file
  order.
- When the handler returns nothing, the record is filtered out without a log
  message.
- When the handler fails with a parse error or a number-format error, an
  error is logged that names the record number, the file and the error
  message; the record is skipped; and reading continues with the next
  record, so that all bad records in a file are reported in one run.
- Any other failure in the handler is not caught. It ends the read and is
  raised to the caller.

*Source: `utils/csv/CsvBaseReader.java` `parse()`.*

**[UTIL-226]** (Core) File-level failures MUST be handled as follows.

| Failure | Behavior |
|---|---|
| The file does not exist or cannot be opened, and it is required | Error logged (`Required CSV file <name> not found.`); the result is an empty list |
| The file does not exist or cannot be opened, and it is not required | Info logged; the result is an empty list |
| An input/output error, or malformed quoting, while reading the header record | Error logged; the result is an empty list |
| Duplicate column names in the header | Not caught; raised to the caller |
| An input/output error, or malformed quoting, while reading a data record | Not caught; raised to the caller when the reader reaches that record |

"Malformed quoting" means a character other than whitespace between a closing
quote and the next separator, or the end of the file inside a quoted field.
In no case does the reader itself stop the process; whether a missing
required file or an empty result is fatal is decided by the caller (see
`04-gtfs-import.md`). *Source: `utils/csv/CsvBaseReader.java` `parse()`
(`catch` clauses); Commons CSV 1.1, whose record iterator wraps input/output
errors in an unchecked exception.*

**[UTIL-228]** (Core) Each call that asks a reader for its rows reads the
file again from the start and returns a new list. During a long read, a
progress message is logged at info level at most once every 5 seconds,
checked every 20 000 records. *Source: `utils/csv/CsvBaseReader.java`
`get()`, `get(int)`, `parse()`.*

#### Reading a value from a record

**[UTIL-227]** (Core) A row object reads each column through one of three
accessors, which differ only in whether the value is required:

| Accessor | Required when |
|---|---|
| required value | always |
| required unless supplemental | the file is not a supplemental file |
| optional value | never |

Each MUST behave as follows.

1. If the column is not in the header, or lies beyond the end of this record,
   the result is null. If the value is required, an error is logged:
   `Column <name> not defined in file "<file>" yet it is required`.
2. Otherwise the field is trimmed: characters with a code of U+0020 or below
   are removed from both ends. No other whitespace is removed.
3. If the trimmed value is empty, the result is null. If the value is
   required, an error is logged: `For file "<file>" line number <n> for
   column <name> value was not set yet it is required`.
4. Otherwise the result is the trimmed value.

A missing required value is only logged. The record is not rejected at this
level; the row object receives null and the code that uses it decides what
happens. *Source: `utils/csv/CsvBase.java` `getRequiredValue()`,
`getRequiredUnlessSupplementalValue()`, `getOptionalValue()`, `getValue()`.*

**[UTIL-229]** (Core) Three typed accessors build on the optional value of
UTIL-227. Each returns null when the optional value is null.

| Accessor | Result for a non-null value |
|---|---|
| optional boolean | true when the value is exactly `1`, `t` or `true` (case-sensitive); false for anything else |
| optional integer | the value parsed as a base-10 32-bit integer with an optional sign; if it does not parse, an error is logged and the result is null |
| optional double | the value parsed as a 64-bit float in Java syntax; if it does not parse, an error is logged and the result is null |

*Source: `utils/csv/CsvBase.java` `getOptionalBooleanValue()`,
`getOptionalIntegerValue()`, `getOptionalDoubleValue()`.*

**Porting note:** Java's float syntax also accepts `NaN`, `Infinity`,
hexadecimal floats and a trailing `d` or `f` (`1.5f`). Go's
`strconv.ParseFloat` accepts a slightly different set (`Inf`, underscores in
some forms). Real feeds do not contain these; reject or accept them
consistently and document the choice.

**[UTIL-230]** (Core) A row object that is not read from a file (one built
in memory to be written to, or merged with, a supplemental file) has line
number −1, no file name, and is treated as supplemental. A row object built
by copying another keeps the original's line number, file name and
supplemental flag. *Source: `utils/csv/CsvBase.java` constructors.*

#### Writing a file

**[UTIL-231]** (Extended) A CSV writer is created from a file name and an
append flag. It MUST create the file's directory if needed (the directory is
the part of the name before the last `/`, or before the last `\` if there is
no `/`), open the file as UTF-8 without a byte-order mark, appending when the
flag is set and replacing otherwise, and then write the file-specific header
line if the file did not already exist or the append flag is not set.
*Source: `utils/csv/CsvWriterBase.java` constructor.*

**[UTIL-232]** (Extended) Values are appended with no quoting or escaping;
separators and line terminators are written by the file-specific subclass. A
null value writes nothing. An integer is written in decimal. A 64-bit float
is written with the fixed-decimal format with 2 decimals (UTIL-040). Any
other value, including a 32-bit float, is written using its default text
form. *Source: `utils/csv/CsvWriterBase.java` `append(Integer)`,
`append(Double)`, `append(Object)`.*

**Quirk:** Because nothing is quoted, a value containing a comma, a quote or
a line break produces a file that cannot be read back correctly. If opening
the file fails, the stack trace is printed to standard error and the writer
is left unusable; the first write then fails with a null-pointer error.

### 3.16 The `misc` package

**[UTIL-250]** (Legacy) `misc/HibernateTest` and `misc/Test` are developer
tools with no caller. A reimplementation MAY omit them.
*Source: `misc/HibernateTest.java`, `misc/Test.java`.*

## 4. Configuration

Three parameters are registered by classes in this section. The complete
catalogue is in `02-configuration-and-runtime.md`.

| Parameter | Type | Default | Effect |
|---|---|---|---|
| `transitclock.db.encryptionPassword` | string | a placeholder (`utils/Encryption.java`) | Password from which the key for encrypting and decrypting stored database passwords is derived (UTIL-160). Must be ASCII. Changing it makes existing encrypted values unreadable. |
| `transitclock.utils.emailConfigFile` | string | `/usr/local/transitclock/config/emailconfig.properties` | Path of the Java properties file holding the SMTP settings (UTIL-170). |
| `transitclock.core.timezone` | string | none (unset) | Zone name, such as `America/Los_Angeles`, installed as the default zone by `TimeZoneSetter.setTimezone()` (UTIL-114). Not read by Core, which takes its zone from the agency record (UTIL-061). |

Fixed values that are not configurable, collected for reference:

| Value | Where | Meaning |
|---|---|---|
| 6 371 000 m | UTIL-010 | Earth radius |
| 20 hours | UTIL-067 | Window for placing a time of day near a reference time |
| 12 hours | UTIL-068, UTIL-069 | Half-day wrap for comparing times of day |
| 120 000 ms | UTIL-044 | Switch from seconds to minutes in elapsed-time text |
| 3 000 m | UTIL-042 | Switch from metres to kilometres in distance text |
| 10 000 | UTIL-043 | Switch to the next larger memory unit |
| 8 digits | UTIL-131 | Width of the zero-padded number in a sort key |
| 10° and 1.5× | UTIL-017 | Limits on the stub when offsetting a shape vertex |
| 1 000 iterations, 8-byte salt | UTIL-160 | Key derivation for stored passwords |
| `-` | UTIL-221 | CSV comment marker |
| 20 000 records, 5 s | UTIL-228 | CSV progress logging |

## 5. Porting notes

- **Floating point.** Use `float64` and the `math` package, define `rad` and
  `deg` as single multiplications by the constants of UTIL-018, evaluate each
  formula in the order written, and wrap every product that feeds an addition
  or subtraction in an explicit `float64(...)` conversion so that the Go
  compiler cannot fuse it (UTIL-018 porting note). `sqrt` is identical in
  Java and Go. `sin`, `cos` and `atan2` are not: the two languages can differ
  by one unit in the last place, which no formula can prevent. The geometric
  thresholds of the system (metres) are far above that, but two kinds of
  result are sensitive to the last bit and must be expected to differ from
  Java now and then: the winner between two almost exactly equidistant
  segments in a spatial match, and a duration in whole milliseconds obtained
  by truncating a product in which a distance ratio is within a few units in
  the last place of an integer (`08-prediction-generation.md` PRED-012 to
  PRED-014; the difference is 1 ms). Tests that compare such values with
  recorded Java output need a tolerance of 1 ms per truncation involved.
  Vehicle speed and heading are 32-bit floats in Java (see
  `01-domain-model-and-schema.md`); keep them as `float32` where they are
  stored or serialized, and widen to `float64` before formatting.
- **Integer division.** Java's `/` and `%` on integers truncate toward zero
  and give a remainder with the sign of the dividend, exactly like Go's. The
  steps in UTIL-067 and UTIL-071 can be transcribed directly.
- **Time zones.** Replace the default zone and the zone-bound Time object
  with an explicit `*time.Location` passed to each function. The three-way
  split of UTIL-062 collapses to "the agency zone" in the Core process,
  because there the default zone and the agency zone are the same.
- **Date layouts.** The Go layout for `MM-dd-yyyy HH:mm:ss.SSS z` is
  `01-02-2006 15:04:05.000 MST`. Go prints the abbreviation stored in the
  zone database; Java prints its own short name. They agree for zones with
  conventional abbreviations (`PST`, `EDT`, `GMT`, `IST`). For zones whose
  database abbreviation is numeric they differ: on JDK 21
  `America/Sao_Paulo` prints `BRT` where Go prints `-03`.
- **Date parsing.** Do not use `time.Parse` for UTIL-073: it requires
  two-digit minutes and seconds, rejects leftover text, and range-checks
  fields. Write a small parser that follows UTIL-074.
- **CSV.** Go's `encoding/csv` differs from Commons CSV in ways that matter
  here: it does not treat a lone carriage return as a record terminator; by
  default it fails on records with a different number of fields from the
  first (set `FieldsPerRecord = -1`); it fails on a `"` inside an unquoted
  field unless `LazyQuotes` is set, and with `LazyQuotes` it no longer fails
  on malformed quoting; and it fails on whitespace after a closing quote. Its
  `Comment` option matches UTIL-221. A hand-written tokenizer of about a
  hundred lines that implements UTIL-221 is the safer choice. The Java code
  also interns every value it reads to save memory; that is an optimisation
  with no observable effect.
- **Trimming.** Java's `String.trim()` removes characters up to U+0020 only.
  Go's `strings.TrimSpace` also removes Unicode spaces such as U+00A0. Use
  `strings.TrimFunc` with `r <= ' '` to match UTIL-227.
- **String order.** Java compares strings by UTF-16 code unit; Go compares by
  byte. The orders agree for all text in the Basic Multilingual Plane, which
  covers every identifier seen in practice.
- **Threads.** A module becomes a goroutine with a deferred `recover` that
  performs UTIL-204. Go has no catchable out-of-memory error; the runtime
  aborts the process itself, which satisfies the intent of UTIL-205. A
  bounded executor becomes a fixed pool of worker goroutines (UTIL-200) plus
  a buffered channel of capacity N used as a semaphore that bounds the tasks
  running or waiting: send before handing the task to the pool, receive in a
  deferred call when it finishes. Thread names become a field on the logger.
- **Composite keys.** Each `MapKey` subclass becomes a small struct of
  comparable fields used directly as a Go map key. Distinct struct types
  give the "same key type" rule of UTIL-150 for free.
- **Encryption.** `crypto/md5`, `crypto/des` and `crypto/cipher`
  (`NewCBCDecrypter`) are sufficient; PKCS#5 padding is a few lines.
  AT-UTIL-066 gives a value to test against.
- **E-mail settings file.** The file is in Java properties format:
  `key=value` or `key: value` lines, `#` or `!` comment lines, and backslash
  escapes. A minimal reader for that format is enough.
- **Locale.** Java's number and date formatters depend on the JVM's default
  locale. Every expected value in this section assumes a US English locale,
  which is what deployments use. A reimplementation should be
  locale-independent.

## 6. Acceptance tests

Coordinates are written `(latitude, longitude)`. Where a tolerance is given,
the result must be within that tolerance of the expected value. `R` is
6 371 000.

UTIL-001 is a statement of scope and has no test of its own; it is met when
the tests of this section pass.

### Geometry

#### AT-UTIL-001 — Unit conversion constants are consistent

- Covers: UTIL-010
- Source: existing test `transitclock/src/test/java/org/transitclock/utils/GeoTest.java` `unitConstantsAreConsistent()`

| Expression (32-bit float arithmetic) | Expected | Tolerance |
|---|---|---|
| `KPH_TO_MPS × 3600 / 1000` | 1.0 | 0.001 |
| `MPH_TO_MPS × MPS_TO_MPH` | 1.0 | 0.001 |
| `converKmPerHrToMetersPerSecond(10)` | `KPH_TO_MPS × 10` (2.77778) | 0.0001 |

#### AT-UTIL-002 — Distance between two locations

- Covers: UTIL-011, UTIL-012
- Source: existing tests `GeoTest.java` `distanceBetweenIdenticalPointsIsZero()`, `oneDegreeOfLatitudeIsAboutMeridianArc()`, `haversineAndEquirectangularAgreeOnSmallDistances()`, `distanceLongitudeShrinksAtHighLatitude()`; the two rows marked derived show their arithmetic

| A | B | Expected `distance` (UTIL-011) | Expected haversine (UTIL-012) | Tolerance |
|---|---|---|---|---|
| (37.5, −122.0) | (37.5, −122.0) | 0.0 | 0.0 | 1e-9 |
| (0.0, 0.0) | (1.0, 0.0) | π × R / 180 = 111 194.93 | 111 194.93 | 1.0 |
| (37.80000, −122.43600) | (37.80050, −122.43650) | equal to the haversine result | equal to the `distance` result | 0.1 |
| (0.0, 0.0) to (0.0, 1.0), compared with (60.0, 0.0) to (60.0, 1.0) | | the second `distance` divided by the first is 0.5 | | 0.005 |
| (37.80000, −122.43600) | (37.80050, −122.43650) | derived: `x = rad(−0.0005) × cos(rad(37.80025))`, `y = rad(0.0005)`, `sqrt(x² + y²) × R` = 70.859 | | 0.001 |
| (60.0, 0.0) | (60.0, 1.0) | derived: `rad(1) × cos(rad(60)) × R` = 0.5 × 111 194.93 = 55 597.46 | | 0.01 |

#### AT-UTIL-003 — Distance from a location to a segment, and distance along it

- Covers: UTIL-014
- Source: existing tests `GeoTest.java` `distanceToVectorPerpendicularInsideSegment()`, `distanceBeyondEndOfVectorFallsBackToEndpoint()`, `distanceBeforeStartOfVectorFallsBackToStartPoint()`, `zeroLengthVectorHandledWithoutNaNInDistance()`, `matchDistanceAlongVectorMidpointIsHalfLength()`, `matchDistanceAlongVectorClampsOutsideSegment()`

Given the segment `V` from `L1` = (0.0, −0.001) to `L2` = (0.0, 0.001), whose
length is `distance(L1, L2)` = 0.002 × π × R / 180 = 222.390 m:

| P | `distance(P, V)` | `distanceIfMatch(P, V)` | `matchDistanceAlongVector(P, V)` | Tolerance |
|---|---|---|---|---|
| (0.001, 0.0) | 0.001 × π × R / 180 = 111.195 | 111.195 | half the segment length = 111.195 | 1.0 |
| (0.0, 0.005) | `distance(P, L2)` (444.780) | NaN | the segment length (222.390) | 1e-6 for the distance, 1e-9 for the distance along |
| (0.0, −0.005) | `distance(P, L1)` (444.780) | NaN | 0.0 | 1e-6 for the distance, 1e-9 for the distance along |

Given the zero-length segment `V` from (0.001, 0.001) to (0.001, 0.001) and
`P` = (0.0, 0.0):

| Function | Expected | Tolerance |
|---|---|---|
| `distance(P, V)` | `distance(P, (0.001, 0.001))` | 1e-9 |
| `distanceIfMatch(P, V)` | NaN | |
| `matchDistanceAlongVector(P, V)` | 0.0 | 1e-9 |

#### AT-UTIL-004 — Offsetting a location

- Covers: UTIL-013
- Source: existing tests `GeoTest.java` `offsetByZeroIsIdentity()`, `offsetAndInverseOffsetRoundTrip()`, `offsetPushesLatAndLonTheRightWay()`; the last row is derived

| Location | Offset (deltaX, deltaY) in metres | Expected | Tolerance (degrees) |
|---|---|---|---|
| (37.5, −122.0) | (0, 0) | (37.5, −122.0) | 1e-12 |
| (37.5, −122.0) | (100, 50), and then (−100, −50) applied to the result | (37.5, −122.0) | 1e-6 |
| (0.0, 0.0) | (111195, 111195) | (1.0, 1.0) | 0.001 |
| (0.0, 0.0) | (0, −30) | derived: latitude `−deg(30 / R)` = −0.000269796, longitude 0.0 | 1e-9 |

#### AT-UTIL-005 — Heading compatibility

- Covers: UTIL-015
- Source: existing tests `GeoTest.java` `headingOKWhenVehicleHeadingUnknown()`, `headingOKWrapsAcrossZero()`, `headingOKIsStrict()`, `headingOKRejectsLargeDelta()`; rows marked derived follow the steps of UTIL-015

| Vehicle heading | Segment heading | Allowable delta | Expected | Source |
|---|---|---|---|---|
| NaN | 123 | 10 | true | existing |
| 10 | 350 | 30 | true | existing |
| 350 | 10 | 30 | true | existing |
| 30 | 0 | 30 | false | existing |
| 29 | 0 | 30 | true | existing |
| 90 | 0 | 30 | false | existing |
| 180 | 0 | 30 | false | existing |
| 0 | 360 | 1 | true | derived: delta 360 is not above 360; above 180, so 360 − 360 = 0 |
| 720 | 0 | 1 | true | derived: 720 − 360 = 360; then 360 − 360 = 0 |
| 10 | NaN | 30 | false | derived: delta is NaN and `NaN < 30` is false |

#### AT-UTIL-006 — Formatting of coordinates, distances, headings and speeds

- Covers: UTIL-040, UTIL-041
- Source: existing tests `GeoTest.java` `distanceFormatHandlesSpecialValues()`, `headingFormatHandlesNaN()`, `speedFormatHandlesNaN()`; rows marked derived apply UTIL-040

| Call | Expected | Source |
|---|---|---|
| `Geo.distanceFormat(NaN)` | `NaN` | existing |
| `Geo.distanceFormat(largest finite float64)` | `Double.MAX_VALUE` | existing |
| `Geo.distanceFormat(null)` | `null` | existing |
| `Geo.headingFormat(NaN)` | `NaN` | existing |
| `Geo.speedFormat(NaN)` | `NaN` | existing |
| `Geo.format(37.123456)` | `37.12346` | derived: sixth decimal 6 rounds the fifth up |
| `Geo.format(−122.4360049)` | `-122.43600` | derived |
| `Geo.distanceFormat(123.456)` | `123.46m` | derived |
| `Geo.distanceFormat(0.125)` | `0.12m` | derived: 0.125 is exact in binary, a tie, and rounds to the even digit 2 |
| `Geo.distanceFormat(2.675)` | `2.67m` | derived: the stored value is 2.67499999999999982… |
| `Geo.distanceFormat(−0.001)` | `-0.00m` | derived |
| `Geo.headingFormat(90.25)` | `90.2 deg` | derived: 90.25 is exact in a 32-bit float, a tie, and rounds to the even digit 2 |
| `Geo.speedFormat(12.35)` (32-bit float) | `12.4m/s` | derived: the 32-bit float nearest 12.35 is 12.3500003815 |
| `Geo.oneDigitFormat(12.35)` (64-bit float) | `12.3` | derived: the 64-bit float nearest 12.35 is 12.3499999999999996 |

#### AT-UTIL-007 — Shifting shape points to the right

- Covers: UTIL-016, UTIL-017
- Source: derived. `Vector.angle()` is 0 for a vector pointing due east, π/2 for due north, −π/2 for due south and π for due west. `deg(30 / R)` = 0.000269796 and `deg(45 / R)` = 0.000404695. Tolerance 1e-9 degrees.

| Call | Arithmetic | Expected |
|---|---|---|
| `rightOffsetBeginningLoc((0, 0), (0, 0.001), 30)` | θ = 0; deltaX = 30 × sin 0 = 0; deltaY = −30 × cos 0 = −30 | (−0.000269796, 0.0) |
| `rightOffsetEndLoc((0, 0), (0, 0.001), 30)` | same deltas applied to the second point | (−0.000269796, 0.001) |
| `rightOffsetBeginningLoc((0, 0), (0.001, 0), 30)` | θ = π/2; deltaX = 30; deltaY = −30 × cos(π/2) ≈ 0 | (0.0, 0.000269796) |
| `rightOffsetVertex((0, −0.001), (0, 0), (0, 0.001), 30)` — straight on, heading east | between = π; stubAngle = −π/2; stubLength = 30 / sin(π/2) = 30; stub = (0, −30) | (−0.000269796, 0.0) |
| `rightOffsetVertex((0, −0.001), (0, 0), (−0.001, 0), 30)` — east, then a right turn to south | a2 = −π/2; between = π/2; stubAngle = −3π/4; stubLength = 30 / sin(π/4) = 42.43, below the cap of 45; stub = (−30, −30) | (−0.000269796, −0.000269796) |
| `rightOffsetVertex((0, 0.001), (0, 0), (0, 0.001), 30)` — west, then straight back east | a1 = π, a2 = 0; between = 0, below 10°, so stubLength = 0 | (0.0, 0.0) |
| `rightOffsetVertex((0, −0.001), (0, 0), (0, −0.001), 30)` — east, then straight back west | a1 = 0, a2 = π; between = 2π; 30 / sin(π) is enormous, capped to 45; stubAngle = −π + π = 0; stub = (45, 0) | (0.0, 0.000404695) |

#### AT-UTIL-008 — Degrees to radians and back are single multiplications

- Covers: UTIL-018
- Source: derived (one binary64 multiplication by the constant of UTIL-018; the same values are printed by JDK 21 `Math.toRadians` and `Math.toDegrees`)

The expected values are exact. The result MUST have the bit pattern shown,
on every platform. The last column shows what the two-operation form
`x × π / 180` gives; where it differs, an implementation using that form
fails this test.

| Expression | Expected | Bit pattern (binary64, hexadecimal) | `x × π / 180` |
|---|---|---|---|
| `rad(38.953651)` | 0.6798694656227817 | `3fe5c17d9c0cc354` | 0.6798694656227816 |
| `rad(−77.444283)` | −1.3516577251962716 | `bff5a063d9d1a8ed` | −1.3516577251962718 |
| `rad(38.951704)` | 0.6798354840622454 | `3fe5c1365856a542` | 0.6798354840622453 |
| `rad(38.896633)` | 0.6788743137898796 | `3fe5b9569ffa4d9e` | 0.6788743137898795 |
| `rad(38.884763)` | 0.6786671432076679 | `3fe5b7a4281e4b38` | 0.6786671432076677 |
| `rad(−77.447189)` | −1.3517084444643346 | `bff5a09908ab38ba` | the same |
| `rad(10)` | 0.17453292519943295 | `3fc657184ae74487` | the same |
| `rad(180)` | 3.141592653589793 | `400921fb54442d18` | the same |
| `deg(1)` | 57.29577951308232 | `404ca5dc1a63c1f8` | |
| `deg(30 / R)` | 0.00026979648177561917 | `3f31ae6f10d868ca` | |
| `deg(45 / R)` | 0.00040469472266342876 | `3f3a85a699449d2f` | |

#### AT-UTIL-009 — Lengths of the recorded 5A stop paths

- Covers: UTIL-011, UTIL-018
- Source: recorded (`golden/wmata-5a-golden.txt`, section `CONFIG`: the vertices are the `stopPathVertices` lines and the three-decimal lengths are the `length=` values of the `stopPath` lines; `golden-A` step 3 for the first row). The full-precision column is derived by evaluating UTIL-011 on those vertices in Java arithmetic (JDK 21).

Each row is one straight segment between consecutive recorded vertices of
trip pattern `shape_5A:01_14253_to_17201_a2cf332e`. The length of a stop path
is the sum of its segments, added in order.

| Stop path | From | To | `distance` at full precision | Recorded, three decimals |
|---|---|---|---|---|
| 0 | (38.953651, −77.447189) | (38.953651, −77.447189) | 0.0 | 0.000 |
| 1, first segment | (38.953651, −77.447189) | (38.95364, −77.444283) | 251.28849959545104 | 251.288 (distance along the stop path at the second vertex) |
| 1, second segment | (38.95364, −77.444283) | (38.951704, −77.383009) | 5302.8850023071445 | |
| 1, whole | | | 251.28849959545104 + 5302.8850023071445 = 5554.1735019025955 | 5554.174 |
| 2 | (38.951704, −77.383009) | (38.896633, −77.071622) | 27624.496845554084 | 27624.497 |
| 3 | (38.896633, −77.071622) | (38.884752, −77.023237) | 4391.074962539037 | 4391.075 |
| 4 | (38.884752, −77.023237) | (38.884763, −77.021489) | 151.30354337332722 | 151.304 |

Then every computed distance is within 1 × 10⁻¹⁰ m of the full-precision
column (the tolerance allows for the cosine of UTIL-018's porting note; the
zero-length row is exactly 0.0)
And each value formatted with three decimals (UTIL-040) equals the recorded
column
And the sum of the five stop path lengths formatted with three decimals is
`37721.049`, the recorded `length` of the trip pattern.

The tolerance separates the two readings of `rad`: with `x × π / 180` the
first segment of stop path 1 comes out as 251.28849959434754 and the second as
5302.885002308272, each 1.1 × 10⁻⁹ m away, and stop path 3 as
4391.0749625388235, 2.1 × 10⁻¹⁰ m away.

### Time

#### AT-UTIL-010 — Time constants

- Covers: UTIL-060
- Source: existing test `transitclock/src/test/java/org/transitclock/utils/TimeTest.java` `msConstantsHangTogether()`

| Constant | Expected |
|---|---|
| `MS_PER_SEC` | 1000 |
| `MS_PER_MIN` | 60000 |
| `MS_PER_HOUR` | 3600000 |
| `MS_PER_DAY` | 86400000 |

#### AT-UTIL-011 — Parsing a time of day

- Covers: UTIL-070
- Source: existing tests `TimeTest.java` `parseTimeOfDayHandlesHhMmSs()`, `parseTimeOfDayHandlesHhMm()`, `parseTimeOfDayHandlesGtfsOverflowHours()`, `parseTimeOfDayHandlesNegativeValues()`; rows marked derived follow the steps of UTIL-070

| Input | Expected | Source |
|---|---|---|
| `01:02:03` | 3723 | existing |
| `12:00:00` | 43200 | existing |
| `23:59:59` | 86399 | existing |
| `12:00` | 43200 | existing |
| `01:00` | 3600 | existing |
| `28:15:00` | 101700 (28 × 3600 + 15 × 60) | existing |
| `-01:00:00` | −3600 | existing |
| `-01:02:03` | −3723 | existing |
| `8:05` | 29100 (8 × 3600 + 5 × 60) | derived |
| `1:2:3` | 3723 | derived |
| `00:90:00` | 5400 (90 × 60; no range check) | derived |
| `12:xx` | number-format error | derived |
| ` 08:00:00` (leading space) | number-format error | derived |
| `1:2:3:4` | number-format error (the minutes field is `2:3`) | derived |
| `1200` | index-out-of-range error (no colon) | derived |
| empty string | index-out-of-range error | derived |

#### AT-UTIL-012 — Rendering a time of day

- Covers: UTIL-071
- Source: existing tests `TimeTest.java` `timeOfDayStrFormatsZeroPaddedHhMmSs()`, `timeOfDayStrAllowsOverflowAndNegativeValues()`, `timeOfDayStrNullIntegerReturnsNull()`, `timeOfDayShortStrFormatsHhMm()`, `timeOfDayShortStrNullIntegerReturnsNull()`, `parseTimeOfDayRoundTripsViaTimeOfDayStr()`; rows marked derived follow UTIL-071

| Function | Input | Expected | Source |
|---|---|---|---|
| `timeOfDayStr` | 0 | `00:00:00` | existing |
| `timeOfDayStr` | 3723 | `01:02:03` | existing |
| `timeOfDayStr` | 86399 | `23:59:59` | existing |
| `timeOfDayStr` | 101700 | `28:15:00` | existing |
| `timeOfDayStr` | −3600 | `-01:00:00` | existing |
| `timeOfDayStr` | −3723 | `-01:02:03` | existing |
| `timeOfDayStr` | null | null | existing |
| `timeOfDayShortStr` | 3723 | `01:02` | existing |
| `timeOfDayShortStr` | −3600 | `-01:00` | existing |
| `timeOfDayShortStr` | null | null | existing |
| `timeOfDayStr` | 360000 | `100:00:00` | derived |
| `timeOfDayShortStr` | 3599 | `00:59` (seconds truncated) | derived |

And for each of 0, 3723, 43200, 86399, 101700 and −3723:
`parseTimeOfDay(timeOfDayStr(x))` equals `x` (existing).

#### AT-UTIL-013 — Elapsed-time text

- Covers: UTIL-044
- Source: existing tests `TimeTest.java` `elapsedTimeStrShortFormIsSeconds()`, `elapsedTimeStrLongFormIsMinutes()` assert only the suffix; the exact text in every row is derived, with the 32-bit division shown

| `elapsedTimeStr(msec)` | Expected | Arithmetic |
|---|---|---|
| 60000 | `60.0 sec` (existing: ends with ` sec`) | 60000 / 1000 = 60 |
| 180000 | `3.0 min` (existing: ends with ` min`) | 180000 / 60000 = 3 |
| 0 | `0.0 sec` | |
| 1250 | `1.2 sec` | 1.25 is exact in a 32-bit float; a tie rounds to the even digit |
| 1350 | `1.4 sec` | the 32-bit quotient is 1.35000002 |
| 119999 | `120.0 sec` | below 120000, so seconds; 119.999 rounds to 120.0 |
| 120000 | `2.0 min` | not below 120000 |
| −150000 | `-2.5 min` | the absolute value is tested against 120000 |

#### AT-UTIL-014 — Start of day

- Covers: UTIL-065
- Source: existing tests `TimeTest.java` `getStartOfDayTruncatesToMidnightInSpecifiedZone()`, `getStartOfDayIsIdempotent()`, `getStartOfDayHonorsTimeZoneOffset()`

Epoch time 1 705 276 800 000 is 2024-01-15T00:00:00Z.

| Epoch time | Zone | Expected |
|---|---|---|
| 1705320000000 (2024-01-15T12:00:00Z) | UTC | 1705276800000 |
| 1705276800000 (2024-01-15T00:00:00Z) | UTC | 1705276800000 |
| 1705287600000 (2024-01-15T03:00:00Z, which is 19:00 on 14 January in Los Angeles) | America/Los_Angeles | 1705219200000 (2024-01-14T08:00:00Z) |

#### AT-UTIL-015 — Epoch time to time of day

- Covers: UTIL-062, UTIL-063
- Source: existing tests `TimeTest.java` `getSecondsIntoDayReadsCalendarTimeInGivenZone()`, `getMsecsIntoDayIncludesMillis()`; the Los Angeles rows are derived (PST is UTC−8, PDT is UTC−7) and were confirmed on JDK 21

| Function | Zone of the Time object | Epoch time | Expected |
|---|---|---|---|
| `getSecondsIntoDay` | UTC | 1705280523000 (2024-01-15T01:02:03Z) | 3723 (existing) |
| `getMsecsIntoDay` | UTC | 1705276800500 (2024-01-15T00:00:00.500Z) | 500 (existing) |
| `getSecondsIntoDay` | America/Los_Angeles | 1710064799000 (2024-03-10T09:59:59Z = 01:59:59 PST) | 7199 |
| `getSecondsIntoDay` | America/Los_Angeles | 1710066600000 (2024-03-10T10:30:00Z = 03:30:00 PDT) | 12600 |
| `getSecondsIntoDay` | America/Los_Angeles | 1730622600000 (2024-11-03T08:30:00Z = 01:30:00 PDT) | 5400 |
| `getSecondsIntoDay` | America/Los_Angeles | 1730626200000 (2024-11-03T09:30:00Z = 01:30:00 PST) | 5400 |

#### AT-UTIL-016 — Time of day to epoch time near a reference

- Covers: UTIL-067
- Source: existing tests `TimeTest.java` `getEpochTimeSameDayNeedsNoAdjustment()`, `getEpochTimeForwardDayBoundaryRollsBack()`, `getEpochTimeBackwardDayBoundaryRollsForward()`; rows marked derived follow the steps of UTIL-067

Given a Time object for zone UTC. `D` is 1 705 276 800 000
(2024-01-15T00:00:00Z); one hour is 3 600 000 ms.

| Time of day (s) | Reference time | Expected | Source |
|---|---|---|---|
| 3600 (01:00:00) | D + 12 h | D + 1 h | existing |
| 86280 (23:58:00) | D + 2 min | D − 2 min (23:58 on 14 January): the same-day candidate is 23 h 56 min after the reference, so a day is subtracted | existing |
| 120 (00:02:00) | D + 24 h − 2 min | D + 24 h + 2 min (00:02 on 16 January): the same-day candidate is 23 h 56 min before the reference, so a day is added | existing |
| 90000 (25:00:00) | D + 12 h | D + 1 h: hours = 25 mod 24 = 1 | derived |
| 3600 (01:00:00) | D + 22 h | D + 25 h: the candidate D + 1 h is earlier than reference − 20 h = D + 2 h, so a day is added | derived |
| 3600 (01:00:00) | D + 21 h | D + 1 h: the candidate equals reference − 20 h, which is not earlier, so it is kept | derived |
| −60 | D + 12 h | D − 60 s: seconds = 0, minutes = −1, hours = 0; minute −1 carries to 23:59 of 14 January, 12 h 1 min before the reference | derived |

#### AT-UTIL-017 — Time of day to epoch time on daylight-saving transition days

- Covers: UTIL-066, UTIL-067
- Source: derived (PST is UTC−8, PDT is UTC−7); both results were confirmed with `java.util.GregorianCalendar` on JDK 21

Given a Time object for zone America/Los_Angeles.

| Time of day (s) | Reference time | Expected | Reason |
|---|---|---|---|
| 9000 (02:30:00) | 1710097200000 (2024-03-10T19:00:00Z, 12:00 PDT) | 1710066600000 (2024-03-10T10:30:00Z) | 02:30 does not exist on 10 March; with the offset before the jump (UTC−8) it is 10:30Z. That is 8.5 h before the reference, so no day is added. |
| 5400 (01:30:00) | 1730664000000 (2024-11-03T20:00:00Z, 12:00 PST) | 1730626200000 (2024-11-03T09:30:00Z) | 01:30 occurs at 08:30Z (PDT) and at 09:30Z (PST); the later one is chosen. |

#### AT-UTIL-018 — Time of day relative to a reference time of day

- Covers: UTIL-068
- Source: derived, following the steps of UTIL-068

Given a Time object for zone UTC and `D` = 1 705 276 800 000.

| Epoch time | Reference (ms into day) | Expected | Arithmetic |
|---|---|---|---|
| D + 86 280 000 (23:58:00) | 120 000 (00:02:00) | −120 000 | t = 86 280 000; delta = 86 160 000; \|120 000 − (t − 86 400 000)\| = 240 000, which is smaller |
| D + 120 000 (00:02:00) | 86 280 000 (23:58:00) | 86 520 000 | t = 120 000; delta = 86 160 000; the day-before difference is 172 560 000 (not smaller); \|86 280 000 − (t + 86 400 000)\| = 240 000, which is smaller |
| D + 43 200 000 (12:00:00) | 0 | 43 200 000 | delta = 43 200 000; the day-before difference is also 43 200 000, which is not strictly smaller |
| D + 30 000 000 (08:20:00) | 32 400 000 (09:00:00) | 30 000 000 | delta = 2 400 000; neither shift is closer |

#### AT-UTIL-019 — Difference between two times of day

- Covers: UTIL-069
- Source: derived, following UTIL-069

| time1 (s) | time2 (s) | Expected | Arithmetic |
|---|---|---|---|
| 85800 (23:50) | 300 (00:05) | 900 | \|85800 − 300\| = 85500 > 43200, so 86400 − 85500 |
| 300 | 85800 | 900 | symmetric |
| 0 | 43200 | 43200 | not greater than 43200 |
| 0 | 43201 | 43199 | 86400 − 43201 |
| 100000 | 0 | −13600 | 86400 − 100000; the quirk noted under UTIL-069 |

#### AT-UTIL-020 — Parsing a date-time string

- Covers: UTIL-061, UTIL-073, UTIL-074
- Source: derived. 2013-11-23T00:00:00Z is day 16 032 after the epoch, so 16 032 × 86 400 000 = 1 385 164 800 000; 23:55:00 adds 86 100 000; PST is 8 h (28 800 000 ms) behind UTC. Every row was confirmed with `java.text.SimpleDateFormat` on JDK 21.

Given the default zone UTC:

| Input | Expected epoch time | Format that matches |
|---|---|---|
| `11-23-2013 23:55:00` | 1385250900000 | 4 |
| `11-23-2013 23:55` | 1385250900000 | 5 |
| `11-23-2013` | 1385164800000 | 6 |
| `11-23-2013 23:55:00.123 PST` | 1385279700123 | 1 |
| `11-23-2013 23:55:00 PST` | 1385279700000 | 3 |
| `11-23-2013 23:55:00 -0800` | 1385279700000 | 3 |
| `11-23-2013 23:55:00 GMT-08:00` | 1385279700000 | 3 |
| `11-23-2013 23:55:00.5` | 1385250900005 (5 ms, not 500 ms) | 2 |
| `11-23-2013 23:55:00.1234` | 1385250901234 (1 234 ms) | 2 |
| `1-2-2024 3:04:05` | 1704164645000 (2024-01-02T03:04:05Z) | 4 |
| `13-45-2020 25:61:61` | 1613354521000 (2021-02-15T02:02:01Z) | 4 |
| `11-23-2013 23:55:00 garbage` | 1385250900000 (leftover text ignored) | 4 |
| `11/23/2013` | parse error | none |

#### AT-UTIL-021 — Parsing a date string

- Covers: UTIL-076
- Source: derived; confirmed with `java.text.SimpleDateFormat` on JDK 21 in a process started in 2026

Given the default zone UTC and a process started during 2026:

| Input | Expected epoch time |
|---|---|
| `1/15/24` | 1705276800000 (2024-01-15) |
| `01/15/2024` | 1705276800000 |
| `1-15-24` | 1705276800000 |
| `01-15-2024` | 1705276800000 |
| `1/15/99` | 916358400000 (1999-01-15: 99 falls in the window 1946 to 2046 as 1999) |
| `1-15-50` | −629942400000 (1950-01-15) |

#### AT-UTIL-022 — Formatting dates and times

- Covers: UTIL-061, UTIL-078
- Source: derived from the layouts. 1 705 280 523 456 is 2024-01-15T01:02:03.456Z; Los Angeles is 8 hours behind UTC on that date. The rows were confirmed on JDK 21.

| Function | Epoch time | Zone in effect | Expected |
|---|---|---|---|
| `dateStr` | 1705280523456 | UTC | `01-15-2024` |
| `dateTimeStr` | 1705280523456 | UTC | `01-15-2024 01:02:03 UTC` |
| `dateTimeStrMsec` | 1705280523456 | UTC | `01-15-2024 01:02:03.456 UTC` |
| `timeStr` | 1705280523456 | UTC | `01:02:03 UTC` |
| `timeStrNoTimeZone` | 1705280523456 | UTC | `01:02:03` |
| `timeStrMsec` | 1705280523456 | UTC | `01:02:03.456 UTC` |
| `timeStrMsecNoTimeZone` | 1705280523456 | UTC | `01:02:03.456` |
| `dateTimeStrMsec` | 1705280523456 | America/Los_Angeles | `01-14-2024 17:02:03.456 PST` |
| `timeStr` | 1705280523456 | America/Los_Angeles | `17:02:03 PST` |
| `dateStr` | 1705280523456 | America/Los_Angeles | `01-14-2024` |
| `httpDate` | 784111777000 | any | `Sun, 06 Nov 1994 08:49:37 GMT` |
| `httpDate` | 0 | any | `Thu, 01 Jan 1970 00:00:00 GMT` |

Note: "zone in effect" is the zone the formatter uses. Against the Java classes each zone needs its own process whose default zone was set before the `Time` class was first used, and no text naming a zone may have been parsed earlier in that process (the two Quirks under UTIL-061).

### Clocks

#### AT-UTIL-025 — Settable system time and the playback interval timer

- Covers: UTIL-110, UTIL-113
- Source: derived from `SettableSystemTime`, `Core.setSystemTime()` and `PlaybackIntervalTimer.elapsedMsec()`

```
Given a newly created settable clock with no value
Then get() returns 0

Given the system time has been set to 1705276801000
When a playback interval timer is created
And the system time is set to 1705276804000
Then the timer's elapsedMsec() is 3000
When the system time is set to 1705276800500
Then the timer's elapsedMsec() is 500, the absolute value of −500
And the system time reads 1705276800500 on every later call until it is set again
```

#### AT-UTIL-026 — Interval timer

- Covers: UTIL-111
- Source: existing tests `transitclock/src/test/java/org/transitclock/utils/IntervalTimerTest.java` `elapsedMsecIsNonNegativeImmediatelyAfterConstruction()`, `elapsedNanoSecIsNonNegativeImmediatelyAfterConstruction()`, `elapsedTimeIncreasesAfterSleep()`, `resetTimerRestartsFromZero()`, `elapsedNanoSecIsMonotonicOverRepeatedReads()`, `elapsedMsecStrParsesAsNonNegativeNumber()`, `toStringReturnsSameAsElapsedMsecStr()`

These tests state properties, because the timer reads a real clock.

```
Given a newly created interval timer
Then elapsedMsec() is at least 0 and elapsedNanoSec() is at least 0
And two successive readings of elapsedNanoSec() do not decrease
And its text form parses as a number that is at least 0
And its text form and elapsedMsecStr(), read one after the other, differ by less than 5.0

Given a newly created interval timer
When the thread sleeps for 20 ms
Then elapsedMsec() is at least 15 and elapsedNanoSec() is at least 15000000
When the timer is reset
Then elapsedMsec() read immediately afterwards is less than 15
```

### Numbers and strings

#### AT-UTIL-030 — Rounding to a number of decimal places

- Covers: UTIL-120
- Source: existing tests `transitclock/src/test/java/org/transitclock/utils/MathUtilsTest.java` `roundPassesNaNThrough()`, `roundsHalfAwayFromZero()`, `roundTruncatesToRequestedDigits()`; rows marked derived follow the steps of UTIL-120

| `round(v, precision)` | Expected (tolerance 1e-12) | Source |
|---|---|---|
| `round(NaN, 3)` | NaN | existing |
| `round(1.235, 2)` | 1.24 | existing (1.235 × 100 = 123.50000000000001) |
| `round(−1.235, 2)` | −1.24 | existing |
| `round(37.123456, 3)` | 37.123 | existing |
| `round(1.0, 5)` | 1.0 | existing |
| `round(−1.234, 2)` | −1.23 | existing |
| `round(2.5, 0)` | 3.0 | derived: 2.5 + 0.5 = 3.0, truncated |
| `round(−2.5, 0)` | −3.0 | derived: −2.5 − 0.5 = −3.0 |
| `round(0.125, 2)` | 0.13 | derived: 12.5 + 0.5 = 13. Compare `Geo.distanceFormat(0.125)` = `0.12m`: the two rounding rules differ |
| `round(1.005, 2)` | 1.0 | derived: 1.005 × 100 = 100.49999999999999; + 0.5 = 100.99999999999999; truncated to 100 |

#### AT-UTIL-031 — Sum, average, minimum and maximum of a list

- Covers: UTIL-121
- Source: existing tests `MathUtilsTest.java` `sumOfEmptyIsZero()`, `sumAddsValues()`, `averageComputesArithmeticMean()`, `averageOfEmptyIsNaN()`, `minReturnsSmallestValue()`, `minOfEmptyThrows()`, `maxReturnsLargestValue()`, `maxIsFlooredAtZeroForAllNegativeInputs()`, `maxOfEmptyThrows()`

| Call | Expected (tolerance 1e-12) |
|---|---|
| `sum([])` | 0.0 |
| `sum([1.0, 2.0, 3.0])` | 6.0 |
| `sum([−1.5, 1.5])` | 0.0 |
| `average([1.0, 2.0, 3.0])` | 2.0 |
| `average([])` | NaN |
| `min([−3.0, 0.0, 4.5])` | −3.0 |
| `min([])` | error |
| `max([−3.0, 0.0, 4.5])` | 4.5 |
| `max([−5.0, −3.0, −7.0])` | 0.0 |
| `max([])` | error |

#### AT-UTIL-032 — Sort keys and sorting of identifiers

- Covers: UTIL-131, UTIL-132
- Source: existing tests `transitclock/src/test/java/org/transitclock/utils/StringUtilsTest.java` `paddedNamePadsFirstNumericRun()`, `paddedNameLeavesAlphaOnlyNamesUntouched()`, `paddedNamePreservesTrailingSuffix()`, `sortIdsNumericallyOrdersByNumericValue()`, `sortIdsUsesPlainStringOrdering()`; rows marked derived follow UTIL-131

| Call | Expected | Source |
|---|---|---|
| `paddedName("Y2")` | `Y00000002` | existing |
| `paddedName("Y101")` | `Y00000101` | existing |
| `paddedName("downtown")` | `downtown` | existing |
| `paddedName("10A")` | `00000010A` | existing |
| `paddedName("R5X12")` | `R00000005X12` (only the first run of digits is padded) | derived |
| `paddedName("123456789")` | `123456789` (nine digits; nothing is added) | derived |
| `sortIdsNumerically(["Y101", "Y2", "Y10", "Y1"])` | `["Y1", "Y2", "Y10", "Y101"]` | existing |
| `sortIds(["Y2", "Y101", "Y10", "Y1"])` (plain string sort; the function has no production caller) | `["Y1", "Y10", "Y101", "Y2"]` | existing |

#### AT-UTIL-033 — Left padding with spaces

- Covers: UTIL-130
- Source: existing tests `StringUtilsTest.java` `padWithBlanksNullInputReturnsNull()`, `padWithBlanksPrependsSpacesToReachLength()`, `padWithBlanksReturnsOriginalWhenAlreadyLongEnough()`

| Call | Expected |
|---|---|
| `padWithBlanks(null, 5)` | null |
| `padWithBlanks("foo", 5)` | two spaces followed by `foo` |
| `padWithBlanks("foobar", 3)` | `foobar` |
| `padWithBlanks("foo", 3)` | `foo` |

#### AT-UTIL-034 — Fixed-decimal, distance and memory text

- Covers: UTIL-040, UTIL-041, UTIL-042, UTIL-043
- Source: existing tests `StringUtilsTest.java` `nanDigitFormattersReturnNaNLiteral()`, `distanceFormatSwitchesToKilometersAboveThreshold()`, `memoryFormatScalesUnits()`. The existing distance and memory tests assert only the unit suffix; the full text in those rows, and every row marked derived, is derived with the arithmetic shown.

| Call | Expected | Source |
|---|---|---|
| `oneDigitFormat(NaN)`, `twoDigitFormat(NaN)`, `threeDigitFormat(NaN)`, `sixDigitFormat(NaN)` | `NaN` each | existing |
| `StringUtils.distanceFormat(3001)` | `3.0km` (existing: ends with `km`) | 3001 > 3000; 3.001 to one decimal |
| `StringUtils.distanceFormat(500)` | `500.0m` (existing: ends with `m`) | |
| `StringUtils.distanceFormat(3000)` | `3000.0m` | derived: 3000 is not greater than 3000 |
| `memoryFormat(512)` | `512 bytes` (existing: ends with ` bytes`) | |
| `memoryFormat(50000)` | `48KB` (existing: ends with `KB`) | 50000 / 1024 = 48 |
| `memoryFormat(50000000)` | `47MB` (existing: ends with `MB`) | 50000000 / 1024 = 48828; 48828 / 1024 = 47 |
| `memoryFormat(50000000000)` | `46GB` (existing: ends with `GB`) | 48828125; 47683; 46 |
| `memoryFormat(9999)` | `9,999 bytes` | derived: below 10000 |
| `memoryFormat(10000)` | `9KB` | derived: 10000 / 1024 = 9 |
| `memoryFormat(10239999)` | `9,999KB` | derived: 10239999 / 1024 = 9999 |
| `twoDigitFormat(1.005)` | `1.00` | derived: the stored value is 1.00499999999999989… |
| `oneDigitFormat(0.25)` | `0.2` | derived: exact tie, even digit |
| `oneDigitFormat(0.35)` | `0.3` | derived: the stored value is 0.34999999999999997… |
| `sixDigitFormat(−122.5)` | `-122.500000` | derived |
| `percentFormat(0.4231)` | `42.31%` | derived: the example in the code's comment |
| `percentFormat(1.0)` | `100.00%` | derived |

### Collections

#### AT-UTIL-040 — Merging ordered lists

- Covers: UTIL-140, UTIL-141
- Source: existing tests `transitclock/src/test/java/org/transitclock/utils/OrderedCollectionTest.java` `emptyCollectionReturnsEmptyList()`, `addOriginalSeedsListInOrder()`, `identicalListDoesNotDuplicate()`, `newItemsInsertedBetweenAnchors()`, `newItemsAppendedWhenNoAnchorFollows()`, `newItemsPrependedWhenNoAnchorPrecedes()`, `listsAreProcessedInSizeDescendingOrder()`, `loopingRouteHandlesRepeatedItem()`, `multipleListsMergeIntoSingleOrdering()`, `addEmptyListOfListsIsNoop()`, `toStringIncludesListContents()`

| Original list (`addOriginal`) | Lists given to `add`, in the order given | Expected result |
|---|---|---|
| none | none | `[]` |
| `[a, b, c, d]` | none | `[a, b, c, d]` |
| `[a, b, c]` | `[a, b, c]` | `[a, b, c]` |
| `[a, b, c, d]` | `[a, b, b.1, b.2, c, d]` | `[a, b, b.1, b.2, c, d]` |
| `[a, b, c]` | `[a, b, c, d, e]` | `[a, b, c, d, e]` |
| `[c, d]` | `[a, b, c, d]` | `[a, b, c, d]` |
| `[1, 2, 3, 4]` | `[1, x, 4]`, `[1, 2, y, 3, 4]` | `[1, x, 2, y, 3, 4]` (the five-item list is merged first) |
| `[1, 2, 3, 4]` | `[3, 4, 1, 2, 3]` | `[1, 2, 3, 4, 1, 2, 3]` |
| `[a, b]` | an empty list of lists | `[a, b]` |
| `[1, 2, 3, 4]` | `[a21, a22, 1, 2, 3]`, `[1, 2, a31, a32, 3, 4, a35, a36]` | see below |

For the last row the existing test asserts these properties: the result
contains all of `1, 2, 3, 4, a21, a22, a31, a32, a35, a36`; `a21` and `a22`
come before `1`; `2` comes before `a31`; `a32` comes before `3`; `4` comes
before `a35`; and `a35` comes before `a36`. Following UTIL-141 step by step
gives the exact result `[a21, a22, 1, 2, a31, a32, 3, 4, a35, a36]` (derived):
the eight-item list is merged first and gives
`[1, 2, a31, a32, 3, 4, a35, a36]`; the five-item list then inserts `a21, a22`
at position 0 when it reaches `1`.

The existing test `toStringIncludesListContents()` checks only that the text
form of a collection holding `[x, y]` contains `x` and `y`.

#### AT-UTIL-041 — Composite map keys

- Covers: UTIL-150
- Source: existing tests `transitclock/src/test/java/org/transitclock/utils/MapKeyTest.java` `equalsAndHashCodeMatchForSameTwoArgInputs()`, `equalsAndHashCodeMatchForSameThreeArgInputs()`, `equalsAndHashCodeMatchForSameFourArgInputs()`, `notEqualWhenAnyPositionDiffers()`, `twoArgAndThreeArgKeysAreEqualWhenTrailingSlotsAreNull()`, `nullFieldsAreAllowedAndCompareEqual()`, `equalsRejectsNullAndUnrelatedType()`, `reflexiveEquality()`, `subclassIsNotEqualToBaseClassEvenWithSameFields()`, `hashCodeIsCachedAndStable()`, `toStringIncludesAllFourSlots()`, `worksAsKeyInHashMap()`

| Left | Right | Equal (and same hash)? |
|---|---|---|
| key(`x`, `y`) | key(`x`, `y`) | yes |
| key(`x`, `y`, `z`) | key(`x`, `y`, `z`) | yes |
| key(`x`, `y`, `z`, `w`) | key(`x`, `y`, `z`, `w`) | yes |
| key(`a`, `b`, `c`, `d`) | key(`A`, `b`, `c`, `d`) | no |
| key(`a`, `b`, `c`, `d`) | key(`a`, `B`, `c`, `d`) | no |
| key(`a`, `b`, `c`, `d`) | key(`a`, `b`, `C`, `d`) | no |
| key(`a`, `b`, `c`, `d`) | key(`a`, `b`, `c`, `D`) | no |
| key(`a`, `b`) | key(`a`, `b`, null) | yes |
| key(null, `b`) | key(null, `b`) | yes |
| key(null, `b`) | key(`x`, `b`) | no |
| key(`x`, `y`) | null | no |
| key(`x`, `y`) | the string `not a MapKey` | no |
| key(`x`, `y`) | itself | yes |
| key(`x`, `y`) | a key of a different key type holding (`x`, `y`) | no, in both directions |

```
Given an empty map
When key(route1, stop1) is stored with value first
And key(route1, stop2) is stored with value second
And key(route1, stop1) is stored with value third
Then the map has 2 entries
And looking up key(route1, stop1) gives third
And looking up key(route1, stop2) gives second
```

Two further existing cases are Java-specific: the hash code of a key is the
same on repeated calls, and the text form of key(`a`, `b`, `c`, `d`) contains
`o1=a`, `o2=b`, `o3=c` and `o4=d`.

#### AT-UTIL-042 — An absent key and the empty string are the same key

- Covers: UTIL-151
- Source: derived from `ConcurrentHashMapNullKeyOk.modKey()`

```
Given an empty map of the kind described in UTIL-151
When a value V is stored under an absent key
Then looking up the empty string gives V
And looking up an absent key gives V
And the map has 1 entry
```

#### AT-UTIL-043 — Creating a pluggable component from a name

- Covers: UTIL-152
- Source: derived from `ClassInstantiator.instantiate()`; states properties

```
Given a component kind K and a registered implementation named N of kind K
When a component is created from the name N for kind K
Then an instance of N is returned

When a component is created from a name that is not registered
Then nothing is returned and one error is logged that contains the name

When a component is created from the name of an implementation of a different kind
Then nothing is returned and one error is logged
```

### Encryption and e-mail

#### AT-UTIL-065 — Encrypting and decrypting round trip

- Covers: UTIL-160, UTIL-161
- Source: existing tests `transitclock/src/test/java/org/transitclock/utils/EncryptionTest.java` `encryptDecryptRoundTripsSimpleString()`, `encryptDecryptRoundTripsEmptyString()`, `encryptDecryptRoundTripsUnicode()`, `encryptionIsSaltedSoSameInputProducesDifferentCiphertexts()`, `decryptOfTamperedCiphertextThrows()`, `decryptOfGarbageThrows()`

Given any explicit ASCII value of `transitclock.db.encryptionPassword`, for example
`test-password` (the Java tests use the default, which a reimplementation does not
need to have, DATA-242):

| Step | Expected |
|---|---|
| `encrypt("hunter2")` | a non-null string different from `hunter2`; `decrypt` of it is `hunter2` |
| `decrypt(encrypt(""))` | the empty string |
| `decrypt(encrypt("pāsswørd ☃ 中文"))` | `pāsswørd ☃ 中文` |
| `encrypt("sameInput")` called twice | two different strings, each of which decrypts to `sameInput` |
| `decrypt` of `encrypt("original")` with its last 4 characters removed | error |
| `decrypt("not-a-real-ciphertext")` | error |

#### AT-UTIL-066 — Decrypting a value with a known salt

- Covers: UTIL-160, UTIL-161
- Source: derived. The value was built by following UTIL-160 with a fixed salt, using MD5 and DES-CBC from independent tools, and was then decrypted successfully with Jasypt 1.9.2 `BasicTextEncryptor`. It is not a test in this repository.

```
Given transitclock.db.encryptionPassword = "test-password"
And the salt bytes 00 01 02 03 04 05 06 07
Then 1000 rounds of MD5 starting from "test-password" followed by the salt give e5b0ddf6e7f5c61d 76626b4c1c97a1d8
And the DES key is e5b0ddf6e7f5c61d and the initialisation vector is 76626b4c1c97a1d8
And DES-CBC with PKCS#5 padding of the 7 bytes "hunter2" gives f3aa78f297b75eca
When decrypt("AAECAwQFBgfzqnjyl7deyg==") is called
Then the result is "hunter2"
```

#### AT-UTIL-067 — E-mail sender

- Covers: UTIL-170, UTIL-171
- Source: existing test `transitclock/src/test/java/org/transitclock/utils/EmailSenderTest.java` `sessionFieldUsesJakartaMailNamespace()` checks only that the Java class uses the `jakarta.mail` library and has no equivalent in another language. The scenario below is derived from `EmailSender.send()` and states properties.

```
Given an e-mail settings file that names an SMTP server which refuses connections
When send("ops@example.com,oncall@example.com", "subject", "body") is called
Then the call returns normally
And one error is logged with the email marker that contains "subject" and "body"
And no second attempt is made
```

### China map offset

#### AT-UTIL-070 — WGS 84 to GCJ-02 and back

- Covers: UTIL-180, UTIL-181, UTIL-182
- Source: existing tests `transitclock/src/test/java/org/transitclock/utils/ChinaGpsOffsetTest.java` `outOfChinaBoundingBox()`, `insideChinaBoundingBox()`, `transformIsIdentityOutsideChina()`, `transformBackIsIdentityOutsideChina()`, `transformShiftsCoordinatesInsideChina()`, `transformBackRoundTripsInsideChina()`, `roundTripAccurateForMultipleChinaLocations()`, `latLonHoldsConstructedValues()`

| Call | Expected |
|---|---|
| `outOfChina(30.0, 71.0)` | true |
| `outOfChina(30.0, 138.0)` | true |
| `outOfChina(0.0, 110.0)` | true |
| `outOfChina(56.0, 110.0)` | true |
| `outOfChina(39.9042, 116.4074)` (Beijing) | false |
| `outOfChina(34.79521, 113.69259)` (Zhengzhou) | false |
| `outOfChina(31.2304, 121.4737)` (Shanghai) | false |
| `transform(47.6062, −122.3321)` (Seattle) | exactly (47.6062, −122.3321) |
| `transformBack(47.6062, −122.3321)` | exactly (47.6062, −122.3321) |
| `transform(34.79521, 113.69259)` | latitude and longitude each differ from the input by more than 1e-6 and by less than 0.02 |
| `transformBack(transform(34.79521, 113.69259))` | (34.79521, 113.69259) within 1e-6 |
| `transformBack(transform(P))` for P = (39.9042, 116.4074), (31.2304, 121.4737), (22.3193, 114.1694), (43.8383, 125.3245) | P within 1e-5 |

The existing case `latLonHoldsConstructedValues()` checks that a
latitude/longitude pair built from (12.5, −77.25) returns those two values.

### CSV

The CSV tests give the file content with `⏎` for a line feed. They are
derived from `CsvBaseReader.parse()` and `CsvBase.getValue()`; the splitting
into records and fields was confirmed by running Commons CSV 1.1 on the same
inputs. "Row *n*" means the record numbered *n* by UTIL-223.

#### AT-UTIL-080 — Records, line endings, blank lines and comments

- Covers: UTIL-220, UTIL-221, UTIL-223
- Source: derived

| File content | Expected rows (raw field values) |
|---|---|
| `a,b,c⏎1,2,3⏎4,5,6⏎` | row 1: `1`, `2`, `3`; row 2: `4`, `5`, `6` |
| the same with carriage return + line feed as the terminator and none after the last record | the same two rows |
| the same with a lone carriage return as the terminator | the same two rows |
| U+FEFF followed by `a,b,c⏎1,2,3⏎` | column `a` exists; row 1: `1`, `2`, `3` |
| `a,b,c⏎⏎1,2,3⏎⏎⏎4,5,6⏎⏎` | row 1: `1`, `2`, `3`; row 2: `4`, `5`, `6` |
| `a,b,c⏎-- commented⏎1,2,3⏎-4,5,6⏎7,-8,9⏎` | row 1: `1`, `2`, `3`; row 2: `7`, `-8`, `9`. The line `-4,5,6` is dropped. |
| `-- note⏎a,b,c⏎1,2,3⏎` | the header is `a,b,c`; row 1: `1`, `2`, `3` |
| `a,b,c⏎"-4",5,6⏎ -4,5,6⏎` | row 1: `-4`, `5`, `6`; row 2: ` -4` (with its leading space), `5`, `6` |
| `a,b,c⏎` | no rows |
| empty file | no columns, no rows |
| `a,b⏎1,Caf` followed by the single byte `E9` (hexadecimal) and `⏎` | row 1: `1`, `Caf` followed by U+FFFD (observed) |

#### AT-UTIL-081 — Quoting

- Covers: UTIL-221, UTIL-226
- Source: derived

| Record after the header `a,b,c` | Expected |
|---|---|
| `"x,y","line1⏎line2","he said ""hi"""` | one row: `x,y`; `line1`, a line feed, `line2`; `he said "hi"` |
| `x"y,2,3` | `a` is `x"y` |
| ` "x",2,3` | `a` is space, quote, `x`, quote before trimming; the value read through UTIL-227 is `"x"` including the quotes |
| `"x" ,2,3` | `a` is `x` |
| `"x"y,2,3` | the read fails with an error raised to the caller |
| `"x,2,3⏎4,5,6⏎` (no closing quote before the end of the file) | the read fails with an error raised to the caller |

#### AT-UTIL-082 — Header matching and records of the wrong length

- Covers: UTIL-222, UTIL-224, UTIL-226, UTIL-227
- Source: derived

| File content | Expected |
|---|---|
| `a,b,c⏎1,2⏎1,2,3,4⏎1⏎` | row 1: `c` reads as null (and is logged as a column not defined if required); row 2: `a` = `1`, `b` = `2`, `c` = `3`, the fourth field is ignored; row 3: `b` and `c` read as null |
| ` a ,b,c⏎ 1 , 2 ,3⏎` | column `a` is not found (the header field is ` a ` with spaces); `b` reads as `2`; `c` reads as `3` |
| `A,b,C⏎1,2,3⏎` | columns `a` and `c` are not found; `b` reads as `2` |
| `a,b,a⏎1,2,3⏎` | the read fails with an error raised to the caller |
| `a,,c⏎1,2,3⏎` | accepted; `a` = `1`, `c` = `3` |
| `a,,⏎1,2,3⏎` | the read fails with an error raised to the caller (two columns with an empty name) |

#### AT-UTIL-083 — Reading values

- Covers: UTIL-227, UTIL-229, UTIL-230
- Source: derived

Given the file `a,b,c⏎,,⏎"",2,⏎   ⏎ x , 2 ,3⏎` (the fourth line is three
spaces):

| Row | Column | Expected value | Error logged when read as a required value |
|---|---|---|---|
| 1 | `a`, `b`, `c` | null each | `... line number 1 for column <name> value was not set yet it is required` |
| 2 | `a` | null | value was not set, line number 2 |
| 2 | `b` | `2` | none |
| 3 | `a` | null (three spaces trim to nothing) | value was not set, line number 3 |
| 3 | `b`, `c` | null | `Column <name> not defined in file ...` |
| 4 | `a` | `x` | none |
| 4 | `b` | `2` | none |

A row object built in memory rather than read from a file reports line
number −1 and no file name, and its "required unless supplemental" values are
not required (UTIL-230).

Typed optional values:

| Raw value | optional boolean | optional integer | optional double |
|---|---|---|---|
| column absent, or empty | null | null | null |
| `1` | true | 1 | 1.0 |
| `t` | true | null, error logged | null, error logged |
| `true` | true | null, error logged | null, error logged |
| `TRUE` | false | null, error logged | null, error logged |
| `0` | false | 0 | 0.0 |
| `yes` | false | null, error logged | null, error logged |
| `-3` | false | −3 | −3.0 |
| `+3` | false | 3 | 3.0 |
| `1.5` | false | null, error logged | 1.5 |
| `1e3` | false | null, error logged | 1000.0 |

#### AT-UTIL-084 — File-level and record-level failures

- Covers: UTIL-225, UTIL-226, UTIL-228
- Source: derived

```
Given a directory that does not contain stops.txt
When a required reader for stops.txt is asked for its rows
Then the result is an empty list
And one error is logged that contains "Required CSV file" and "not found"

Given the same directory
When a reader for stops.txt that is not required is asked for its rows
Then the result is an empty list
And no error is logged

Given a file with a header and three data records
And a handler that fails with a parse error on record 2
When the reader is asked for its rows
Then the result holds the objects for records 1 and 3, in that order
And one error is logged that names record 2 and the file

Given the same file and a handler that returns nothing for record 2
When the reader is asked for its rows
Then the result holds the objects for records 1 and 3
And nothing is logged for record 2

Given the same file and a handler that fails with any other kind of error on record 2
When the reader is asked for its rows
Then the read fails with that error

Given a readable file
When the reader is asked for its rows twice
Then the file is read twice and two separate, equal lists are returned
```

#### AT-UTIL-085 — Writing a CSV file

- Covers: UTIL-231, UTIL-232
- Source: derived from `CsvWriterBase`

```
Given the directory out/ does not exist
When a writer is created for out/sub/file.txt with append = false
Then out/sub/ is created and the header line is written

Given out/sub/file.txt exists
When a writer is created for it with append = true
Then no header line is written and new lines follow the existing content

Given out/sub/new.txt does not exist
When a writer is created for it with append = true
Then the header line is written
```

| Value appended | Text written |
|---|---|
| integer 5 | `5` |
| 64-bit float 2.5 | `2.50` |
| 64-bit float 1.005 | `1.00` |
| null | nothing |
| string `a,b` | `a,b` (no quotes are added) |

### Files and threads

#### AT-UTIL-090 — Local file name and conditional download

- Covers: UTIL-190, UTIL-191
- Source: derived from `HttpGetFile`

| URL | Directory | Local file name |
|---|---|---|
| `http://example.com/gtfs/latest.zip` | `/tmp/gtfs` | `/tmp/gtfs/latest.zip` |
| `http://example.com/gtfs/latest.zip` | `/tmp/gtfs/` | `/tmp/gtfs/latest.zip` |
| `http://example.com/feed?x=1` | `/tmp/gtfs` | `/tmp/gtfs/feed?x=1` |
| `nofile` | `/tmp/gtfs` | `/tmp/gtfs/DEFAULT_FILE` |

```
Given a server that answers 200 with Last-Modified: Mon, 15 Jan 2024 00:00:00 GMT and a 10-byte body
And no local file
When getFile() is called
Then the request carried the header User-Agency: Transitime
And the local file holds the 10 bytes and its modification time is 1705276800000
And the result is 200

Given the same server and a local file whose modification time is 1705363200000 (one day later)
When getFile() is called
Then the local file is unchanged
And the result is 304

Given a server that answers 404
When getFile() is called
Then no local file is created
And the result is 404
```

#### AT-UTIL-091 — Unzip target directory

- Covers: UTIL-192
- Source: derived from `Zip.unzip()`

Given a zip archive `/data/gtfs/latest.zip` that contains the two entries
`stops.txt` and `trips.txt`:

| `subDirectory` | Returned directory | Files created |
|---|---|---|
| null | `/data/gtfs` | `/data/gtfs/stops.txt`, `/data/gtfs/trips.txt` |
| `sub` | `/data/gtfs/sub` | `/data/gtfs/sub/stops.txt`, `/data/gtfs/sub/trips.txt` |
| `/abs/dir` | `/abs/dir` | `/abs/dir/stops.txt`, `/abs/dir/trips.txt` |

When the archive file does not exist, the result is null and an error is
logged.

#### AT-UTIL-092 — Bounded executor back-pressure

- Covers: UTIL-200, UTIL-201
- Source: derived from `BoundedExecutor.execute()`; states properties

```
Given a bounded executor with limit 2 over a pool of 2 workers
And two submitted tasks that each wait for a signal
When a third task is submitted from another thread
Then that submit call has not returned after 100 ms
When one of the first two tasks is signalled and finishes
Then the third submit call returns and the third task runs
And each of the three tasks has run exactly once

Given a bounded executor with limit 1 over a pool of 1 worker
When a task that fails with an error is submitted
And then a second task is submitted
Then the second task runs
And the failure of the first task was logged at error level
```

#### AT-UTIL-093 — Thread names and unhandled errors

- Covers: UTIL-203, UTIL-204
- Source: derived from `NamedThread`

```
Given a process in which no named thread has been created yet
When three threads are created with base name "avlClient", one with base name "DbQueue" and one with no base name
Then their names are avlClient-1, avlClient-2, avlClient-3, DbQueue-1 and UnnamedThread-1

Given a named thread whose work fails with an error it does not handle
Then the error is logged at error level with the email marker and the thread's name
And the process is still running afterwards
```

#### AT-UTIL-094 — An out-of-memory error ends the process

- Covers: UTIL-205
- Source: derived from `NamedThread.run()` and `BoundedExecutor`

```
Given a named thread whose work fails with an out-of-memory error
  (in a test, work that raises the platform's out-of-memory error directly instead of exhausting memory)
Then the error is logged at error level without the email marker
And the process exits with status 255
And no work queued behind the failed work is run

Given a task submitted to a bounded executor that fails with an out-of-memory error
Then the process exits with status 255
```

A platform whose runtime ends the process by itself on memory exhaustion and
offers no way to intercept it (Go) meets the intent of UTIL-205 without code;
there the test reduces to checking that no recovery handler of the worker
swallows a fatal runtime error. The exit status is then the runtime's (2 in
Go), not 255.

## 7. Open questions

Each item is tagged **Unverified**: it could not be settled from the code
alone and should be checked against the running Java system.

1. **Unverified — zone names in formatted times (UTIL-078).** The short zone
   name printed for `z` comes from the JVM's locale data. For zones whose
   zone-database abbreviation is numeric, the JVM prints a name of its own
   (`BRT` for `America/Sao_Paulo` on JDK 21). Whether any consumer of AVL CSV
   files or logs depends on those names is not known.
2. **Unverified — zone names accepted when parsing (UTIL-074 rule 7).** The
   full set of abbreviations and long names that `SimpleDateFormat` accepts,
   and how it resolves an ambiguous abbreviation such as `CST` or `IST`,
   depends on the JVM version and locale. Only `PST`, numeric offsets and the
   `GMT±hh:mm` form were checked.
3. **Unverified — locale-default fallback in `Time.parse` (UTIL-075).** Which
   inputs it accepts depends on the JVM version and locale. No caller is
   known to rely on it.
4. **Unverified — e-mail headers and transport security (UTIL-170,
   UTIL-171).** No sample settings file is checked in, so the `From` address,
   port and TLS mode used in deployments are not known. The statement that
   the first sender's settings win for the whole process follows from the
   mail library's documented "default session" behavior and was not run.
5. **Unverified — JVM locale in deployments (UTIL-040).** All expected values
   assume a US English locale. If a deployment runs with another locale, its
   number formatting and date parsing differ from this section.
