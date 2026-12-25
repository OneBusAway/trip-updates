# 00 — Conventions used by this specification

This file defines how every other file in `docs/spec/` is written: how
requirements are numbered, how acceptance tests are expressed, and what the
tags mean. Read it before reading or editing any section.

## Purpose of the specification

The specification describes the *observable behavior* of TransitClock (the Java
system in this repository) in enough detail that a team could reimplement it in
another language — Go is the intended target — without reading the Java source.
The Java source remains the reference implementation and settles every
disagreement ("The tie-breaker: the Java decides", below).

## Normative language

The key words MUST, MUST NOT, SHOULD, SHOULD NOT and MAY are used as in
RFC 2119. Text that is not inside a numbered requirement is explanatory.

Each rule has one *owning requirement*: the numbered requirement, in the
section whose scope covers the behavior, that states the rule in full. Many
other places repeat a rule in short form so that the reader can find it: the
Concepts, Configuration and Porting notes parts of every section, the
parameter catalogue in `02-configuration-and-runtime.md`, the tables of
programs and modules in `14-operations-and-tooling.md`, the `README.md`, and
any sentence in one section about what another section's component does.
These are summaries. Build from the owning requirement. If a summary differs
from it, the owning requirement governs, and the difference is a defect in
this specification, not a second rule.

## The tie-breaker: the Java decides

This rule runs through the whole specification and applies to every section,
requirement, summary and acceptance test, although it has no requirement
number: **where the specification and the Java system disagree, the Java system
is right and the specification has a bug.** Repeated reviews kept finding small
errors in this text, so expect to need the rule.

"The Java" means the code in this repository at commit `2eaef5aa`, the version
that was specified and recorded. A later change to the Java is a change to make
in the specification, not a disagreement.

Settle a doubt in this order:

1. **A stated departure stands.** Where a requirement, a Quirk or a Security
   note says that a reimplementation must, should or may do something other than
   what the Java does, follow the specification. That is a decision, not a
   disagreement.
2. **Otherwise the Java decides**, over any requirement, summary or expected
   value. What the Java does when it is run outweighs a reading of its source;
   the values in `golden/` were obtained by running it.
3. **Until the Java has been checked**, build from the owning requirement, not
   from a summary of it.

When an acceptance test fails, first find out what the Java does with the same
input. If the Java would fail the test too, and no stated departure explains
it, correct the test, not the implementation.

The rule is not a reason to copy a defect. If the Java turns out to crash, hang,
lose data or be unsafe in a way the specification does not mention, treat it as
a Quirk that is missing here: record it, and decide with the project owner
whether to copy it. A security problem goes to the maintainers in private.

Correct the specification whenever the rule is used: the owning requirement, its
summaries and the tests that cover it, together.

## Requirement identifiers

Every normative statement is a numbered requirement:

```
**[XYZ-031]** (Core) A spatial match MUST be discarded when the distance from
the AVL location to the matched segment is not less than `transitclock.core.maxDistanceFromSegment`.
*Source: `SpatialMatcher.java` `processPossiblePotentialMatch()`.*
```

- The prefix identifies the section file (table below). Numbers are three
  digits, unique within a file, and never reused. Gaps are allowed.
- The parenthesised word is the conformance tier (see below).
- `Source:` names the Java file and method (or config parameter) the statement
  was derived from, so a reader can check it. Paths are relative to the module's
  `src/main/java/org/transitclock/` unless they start with a module name.

| Prefix | File |
|---|---|
| DATA | `01-domain-model-and-schema.md` |
| RUN | `02-configuration-and-runtime.md` |
| UTIL | `03-utilities.md` |
| GTFS | `04-gtfs-import.md` |
| AVL | `05-avl-ingestion.md` |
| MATCH | `06-matching.md` |
| ARRDEP | `07-arrivals-departures-headways-holding.md` |
| PRED | `08-prediction-generation.md` |
| TT | `09-travel-times-and-prediction-accuracy.md` |
| IPC | `10-service-interfaces.md` |
| API | `11-rest-api.md` |
| FEED | `12-realtime-feeds-and-commands.md` |
| WEB | `13-web-ui-and-reports.md` |
| OPS | `14-operations-and-tooling.md` |
| E2E | `15-end-to-end-acceptance.md` |

Cross-references use the identifier alone (`see XYZ-031`) or the file and
heading (`see 06-matching.md, "Temporal matching"`).

## Conformance tiers

Each requirement carries one tier. A reimplementation states which tiers it
implements.

| Tier | Meaning |
|---|---|
| **Core** | Needed to turn GTFS + a vehicle-location feed into arrival predictions and a GTFS-realtime TripUpdates feed. A reimplementation that omits a Core requirement is not a TransitClock. |
| **Extended** | Real features that the main prediction path does not depend on: reports, the web UI, SIRI, secondary feeds, monitoring, maintenance jobs, optional prediction algorithms. |
| **Legacy** | Agency-specific customizations, deprecated code paths, and integrations with discontinued services. Documented so the decision to drop them is an informed one. A reimplementation MAY omit all of them. |

An implementation that states a tier runs every acceptance test that covers at
least one requirement of that tier. One that builds only part of the Extended tier
lists the Extended features it builds. Steps, table rows and expected values that
depend on a feature outside what it states are skipped, and so is a test whose whole
subject is such a feature. Where a test of a Core rule uses an Extended feature
only as a convenient example, such as an Extended REST endpoint in a test about
API keys, use a Core one instead (section 11 says which endpoint). A line
`- Applies: …` in a test states the condition for that test.

## Tags inside the prose

- **Quirk** — behavior that is surprising, inconsistent, or probably a bug, but
  that the Java system really exhibits. Each quirk says what the code does and
  whether a reimplementation needs to copy it (for example because clients or
  stored data depend on it) or may fix it.
- **Porting note** — non-normative advice for the Go reimplementation: what a
  Java-specific mechanism (Hibernate, RMI, JMS, Ehcache, JSP, static
  singletons, `synchronized`) is for, and what would replace it.
- **Security note** — what a reimplementation must do to be safe at this point.
  It states the required behavior only, and it is normative. A test that covers
  one is a test of the reimplementation, not a recorded Java result. Questions
  about the Java system's own security go to the project's maintainers, in
  private.
- **Unverified** — the author could not establish the behavior from the code
  with confidence. Treat it as a question to settle against the running Java
  system, not as a requirement.

## Configuration parameters

Parameters are always written with their full property name, type and default,
exactly as registered in the code:

```
`transitclock.core.maxDistanceFromSegment` (double, default 60.0, metres)
```

The complete catalogue is in `02-configuration-and-runtime.md`; other sections
describe a parameter where its behavior matters and link back.

## Units and types

- Times of day are seconds after midnight of the service day unless stated;
  they can exceed 86 400 for trips that run past midnight.
- Epoch times are milliseconds since 1970-01-01T00:00:00Z unless stated.
- Distances are metres; speeds are metres per second; headings are degrees
  clockwise from north; latitude and longitude are WGS 84 decimal degrees.
- Where Java uses `float`, `NaN` as "no value", or a `null`, the section says so,
  because it affects serialized output and stored data.

## Acceptance tests

Each section ends with an "Acceptance tests" heading. An acceptance test is a
language-neutral scenario with concrete inputs and concrete expected results. A
Go reimplementation transcribes each one into a `testing` test (table-driven
where the scenario is a table).

```
#### AT-XYZ-012 — AVL report farther than the limit from every segment gives no match

- Covers: XYZ-031, XYZ-032
- Source: existing test `transitclock/src/test/java/org/transitclock/core/SpatialMatcherTest.java` `noMatchWhenTooFar()`
- Fixture: WMATA 5A (see E2E "Fixtures")

Given the configuration `transitclock.core.maxDistanceFromSegment = 60.0`
And trip `868588900` of block `SE-08`
When an AVL report arrives at (38.960000, -77.447485) at 2016-06-20T15:50:00Z
Then no spatial match is produced for that trip
```

Rules:

- The identifier is `AT-<PREFIX>-<nnn>`, numbered independently of the
  requirements.
- `Covers:` lists the requirement identifiers the test exercises. Every Core
  requirement should be covered by at least one acceptance test, in its own
  section or in `15-end-to-end-acceptance.md`.
- `Source:` states where the expected values come from, and is one of:
  - **existing test** — transcribed from a test in this repository, named by
    path and method. These values are known to hold for the Java system.
  - **derived** — worked out by reading the Java code. The arithmetic is shown
    in the test, so a reader can check it.
  - **fixture** — read from a checked-in data file, named by path.
  - **recorded** — printed by the Java system when it was run for this
    specification. The test names the checked-in file that holds the raw
    output, and the section says how it was produced. These values are known
    to hold for the Java system at the commit named there.
- Expected values are never invented. If a number cannot be taken from an
  existing test, a fixture, a recording, or arithmetic shown in the test, the test states the
  expected *property* instead ("the prediction for stop B is later than the
  prediction for stop A") and says so.
- A test states what the Java system does, unless it says otherwise. Where a
  requirement or its Quirk says that a reimplementation must, should, may or
  preferably does something else (in any spelling), or leaves the choice open
  ("decide deliberately", "fix it knowingly"), and the implementation does so,
  that behavior replaces the expected value that pins the quirk. The
  rest of the test still applies, and the implementation records the deviation.
  Some tests give the replaced value; this rule holds for the others too. It
  does not apply where the text says the quirk MUST be copied, or to the
  recorded values of E2E-045.
- A fixture states what the behavior under test needs. Where it leaves
  something open (a position, a neighbouring segment, a stop flag, the time
  since the last report), the implementer chooses a value for which no
  requirement outside `Covers:` changes the asserted result.
- "No event", "no candidate" or "no row" in a derived test is about the
  requirements listed under `Covers:`. If another requirement creates one from
  the same input, the test has not failed. In a test with any other source the
  statement is complete: nothing else was produced.
- Pure functions (geometry, time parsing, string formatting) are given as
  tables of input and expected output.
- Tests use Given / When / Then. Each step is a complete sentence with literal
  values: identifiers, coordinates, timestamps with an explicit zone or as epoch
  milliseconds.

## Section layout

Every section file follows the same outline:

1. **Scope** — what the section covers, which Java packages it was derived
   from, and what it deliberately leaves to other sections.
2. **Concepts** — the vocabulary needed to read the requirements.
3. **Requirements** — grouped under topic headings; algorithms are given as
   numbered steps or pseudocode, data shapes as tables.
4. **Configuration** — the parameters that affect this section.
5. **Porting notes** — non-normative advice for the Go implementation.
6. **Acceptance tests**.
7. **Open questions** — everything tagged Unverified, collected.
