package org.transitclock.db.structs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.Test;
import org.mockito.MockedStatic;
import org.transitclock.applications.Core;
import org.transitclock.core.ServiceUtils;
import org.transitclock.testutil.TransitFixtures;
import org.transitclock.utils.Time;

/**
 * Regression tests for {@link Block#resolveActiveServiceDate} and
 * {@link Block#isActive} across overnight boundaries, adjacent service days,
 * late-overnight ambiguity, and DST clock transitions in the agency timezone.
 */
public class BlockServiceDateTest {

	private static final ZoneId NY = ZoneId.of("America/New_York");

	private static Date nyDate(int year, int month, int day, int hour, int min) {
		return Date.from(ZonedDateTime.of(year, month, day, hour, min, 0, 0, NY).toInstant());
	}

	private static Trip trip(String id, int startSecs, int endSecs) {
		return TransitFixtures.tripWithStops(id, "R1", Arrays.asList(
				TransitFixtures.departOnly(startSecs),
				TransitFixtures.arriveOnly(endSecs)));
	}

	private static Core mockCoreWithServiceDates(Time time, String serviceId,
			LocalDate... activeDates) {
		List<LocalDate> active = Arrays.asList(activeDates);
		ServiceUtils serviceUtils = mock(ServiceUtils.class);
		when(serviceUtils.getServiceIdsForDay(any(Date.class))).thenAnswer(inv -> {
			Date d = inv.getArgument(0);
			LocalDate ld = time.getLocalDate(d);
			return active.contains(ld)
					? Collections.singletonList(serviceId)
					: Collections.emptyList();
		});
		Core core = mock(Core.class);
		when(core.getTime()).thenReturn(time);
		when(core.getServiceUtils()).thenReturn(serviceUtils);
		return core;
	}

	@Test
	public void daytimeTrip_resolvesCurrentAgencyDate() {
		Time time = new Time("America/New_York");
		Block block = TransitFixtures.blockOf("b1", "weekday",
				trip("t1", 17 * 3600 + 10 * 60, 18 * 3600));
		Date avl = nyDate(2026, 11, 16, 17, 15);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mockCoreWithServiceDates(time, "weekday", LocalDate.of(2026, 11, 16));
			coreMock.when(Core::getInstance).thenReturn(core);

			assertThat(block.resolveActiveServiceDate(avl, 0, -1))
					.isEqualTo(LocalDate.of(2026, 11, 16));
		}
	}

	@Test
	public void postMidnight2510Start_resolvesPreviousServiceDate() {
		Time time = new Time("America/New_York");
		int start2510 = 25 * 3600 + 10 * 60;
		int end2600 = 26 * 3600;
		Block block = TransitFixtures.blockOf("b2510", "weekday",
				trip("t-2510", start2510, end2600));
		Date avl = nyDate(2026, 11, 17, 1, 15);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mockCoreWithServiceDates(time, "weekday", LocalDate.of(2026, 11, 16));
			coreMock.when(Core::getInstance).thenReturn(core);

			assertThat(block.resolveActiveServiceDate(avl, 0, -1))
					.isEqualTo(LocalDate.of(2026, 11, 16));
			assertThat(block.isActive(avl, 0, -1)).isTrue();
		}
	}

	@Test
	public void tripStarting1930ContinuingAfterMidnight_resolvesPreviousServiceDate() {
		Time time = new Time("America/New_York");
		Block block = TransitFixtures.blockOf("b1930", "weekday",
				trip("t-1930", 19 * 3600 + 30 * 60, 25 * 3600 + 30 * 60));
		Date avl = nyDate(2026, 11, 17, 0, 30);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mockCoreWithServiceDates(time, "weekday", LocalDate.of(2026, 11, 16));
			coreMock.when(Core::getInstance).thenReturn(core);

			assertThat(block.resolveActiveServiceDate(avl, 0, -1))
					.isEqualTo(LocalDate.of(2026, 11, 16));
		}
	}

	@Test
	public void adjacentDatesWithSameService_disambiguatesByMatchedTrip() {
		Time time = new Time("America/New_York");
		Trip earlyTrip = trip("t-early", 10 * 60, 60 * 60);
		Trip overnightTrip = trip("t-late", 24 * 3600 + 30 * 60, 25 * 3600 + 30 * 60);
		Block block = TransitFixtures.blockOf("b-long", "weekday", earlyTrip, overnightTrip);
		Date avl = nyDate(2026, 11, 17, 0, 45);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mockCoreWithServiceDates(time, "weekday",
					LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 17));
			coreMock.when(Core::getInstance).thenReturn(core);

			assertThat(block.resolveActiveServiceDate(avl, 0, -1, earlyTrip))
					.isEqualTo(LocalDate.of(2026, 11, 17));
			assertThat(block.resolveActiveServiceDate(avl, 0, -1, overnightTrip))
					.isEqualTo(LocalDate.of(2026, 11, 16));
			// Without trip disambiguation, both Monday and Tuesday match 00:10-25:30 -> null
			assertThat(block.resolveActiveServiceDate(avl, 0, -1)).isNull();
			assertThat(block.isActive(avl, 0, -1)).isTrue();
		}
	}

	@Test
	public void lateOvernightTripPastEnd_doesNotFallBackToNextServiceDay() {
		// Block 00:10-25:30, matched trip 24:30-25:30, same service active Monday/Tuesday,
		// AVL Tuesday 01:35 (past 25:30 on Monday, within 00:10-25:30 on Tuesday).
		// Must not fall back to the block window and become Tuesday's service.
		Time time = new Time("America/New_York");
		Trip earlyTrip = trip("t-early", 10 * 60, 60 * 60);
		Trip overnightTrip = trip("t-late", 24 * 3600 + 30 * 60, 25 * 3600 + 30 * 60);
		Block block = TransitFixtures.blockOf("b-long", "weekday", earlyTrip, overnightTrip);
		Date tuesday0135 = nyDate(2026, 11, 17, 1, 35);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mockCoreWithServiceDates(time, "weekday",
					LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 17));
			coreMock.when(Core::getInstance).thenReturn(core);

			assertThat(block.resolveActiveServiceDate(tuesday0135, 0, -1, overnightTrip))
					.isNull();
		}
	}

	@Test
	public void dstFallBackTransition_usesGtfsNoonMinus12hSemantics() {
		// 2025-11-02 02:00 EDT -> 01:00 EST in America/New_York.
		// Instant 2025-11-02T06:30:00Z is the later 01:30 EST:
		// - For service date 2025-11-01 (origin 2025-11-01T04:00:00Z), elapsed is 26:30.
		// - For service date 2025-11-02 (origin 2025-11-02T05:00:00Z), elapsed is 01:30.
		Time time = new Time("America/New_York");
		Date later0130Est = Date.from(Instant.parse("2025-11-02T06:30:00Z"));
		Block satBlock = TransitFixtures.blockOf("b-sat", "saturday",
				trip("t-2510", 25 * 3600 + 10 * 60, 27 * 3600));
		Block sunBlock = TransitFixtures.blockOf("b-sun", "sunday",
				trip("t-0100", 3600, 2 * 3600));

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core satCore = mockCoreWithServiceDates(time, "saturday", LocalDate.of(2025, 11, 1));
			coreMock.when(Core::getInstance).thenReturn(satCore);
			assertThat(satBlock.resolveActiveServiceDate(later0130Est, 0, -1))
					.isEqualTo(LocalDate.of(2025, 11, 1));

			Core sunCore = mockCoreWithServiceDates(time, "sunday", LocalDate.of(2025, 11, 2));
			coreMock.when(Core::getInstance).thenReturn(sunCore);
			assertThat(sunBlock.resolveActiveServiceDate(later0130Est, 0, -1))
					.isEqualTo(LocalDate.of(2025, 11, 2));
		}
	}

	@Test
	public void dstFallBackTransition_tomorrowCandidateResolvesNextServiceDate() {
		Time time = new Time("America/New_York");
		Block block = TransitFixtures.blockOf("b-early", "monday",
				trip("t-0010", 10 * 60, 60 * 60));
		Date nov2BeforeMidnight = nyDate(2025, 11, 2, 23, 50);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mockCoreWithServiceDates(time, "monday", LocalDate.of(2025, 11, 3));
			coreMock.when(Core::getInstance).thenReturn(core);

			assertThat(block.resolveActiveServiceDate(nov2BeforeMidnight, 30 * 60, -1))
					.isEqualTo(LocalDate.of(2025, 11, 3));
		}
	}

	@Test
	public void dstSpringForwardTransition_previousDayLookupUsesCalendarDateNot24hShift() {
		// 2026-03-08 is spring-forward in America/New_York.
		// At 2026-03-09 00:15 EDT (2026-03-09T04:15:00Z), 24h earlier is 2026-03-07 23:15 EST,
		// while the previous calendar date is 2026-03-08 (Sunday).
		Time time = new Time("America/New_York");
		Block block = TransitFixtures.blockOf("b-sun-2400", "sunday",
				trip("t-2400", 24 * 3600, 25 * 3600));
		Date mar9At0015Edt = Date.from(Instant.parse("2026-03-09T04:15:00Z"));

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mockCoreWithServiceDates(time, "sunday", LocalDate.of(2026, 3, 8));
			coreMock.when(Core::getInstance).thenReturn(core);

			assertThat(block.resolveActiveServiceDate(mar9At0015Edt, 0, -1))
					.isEqualTo(LocalDate.of(2026, 3, 8));
			assertThat(block.isActive(mar9At0015Edt, 0, -1)).isTrue();
		}
	}

	@Test
	public void dstSpringForwardTransition_usesGtfsNoonMinus12hSemantics() {
		// 2026-03-08 02:00 EST -> 03:00 EDT in America/New_York.
		// Service date 2026-03-07, 27:00 = 2026-03-08T08:00:00Z (04:00 EDT).
		Time time = new Time("America/New_York");
		Block block = TransitFixtures.blockOf("b-spring", "saturday",
				trip("t-2700", 27 * 3600, 28 * 3600));
		Date at2715 = Date.from(Instant.parse("2026-03-08T08:15:00Z"));

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mockCoreWithServiceDates(time, "saturday", LocalDate.of(2026, 3, 7));
			coreMock.when(Core::getInstance).thenReturn(core);

			assertThat(block.resolveActiveServiceDate(at2715, 0, -1))
					.isEqualTo(LocalDate.of(2026, 3, 7));
		}
	}

	@Test
	public void inactiveService_returnsNullWithoutGuessing() {
		Time time = new Time("America/New_York");
		Block block = TransitFixtures.blockOf("b1", "holiday",
				trip("t1", 10 * 3600, 11 * 3600));
		Date avl = nyDate(2026, 11, 16, 10, 30);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mockCoreWithServiceDates(time, "holiday");
			coreMock.when(Core::getInstance).thenReturn(core);

			assertThat(block.resolveActiveServiceDate(avl, 0, -1)).isNull();
			assertThat(block.isActive(avl, 0, -1)).isFalse();
		}
	}
}
