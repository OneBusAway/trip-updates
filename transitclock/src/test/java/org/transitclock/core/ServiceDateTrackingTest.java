package org.transitclock.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.transitclock.applications.Core;
import org.transitclock.config.ConfigValue;
import org.transitclock.core.autoAssigner.AutoBlockAssigner;
import org.transitclock.core.dataCache.VehicleStateManager;
import org.transitclock.db.hibernate.DataDbLogger;
import org.transitclock.db.structs.AvlReport;
import org.transitclock.db.structs.Block;
import org.transitclock.db.structs.Location;
import org.transitclock.db.structs.StopPath;
import org.transitclock.db.structs.TravelTimesForStopPath;
import org.transitclock.db.structs.TravelTimesForTrip;
import org.transitclock.db.structs.Trip;
import org.transitclock.db.structs.TripPattern;
import org.transitclock.db.structs.VectorWithHeading;
import org.transitclock.gtfs.DbConfig;
import org.transitclock.testutil.TransitFixtures;
import org.transitclock.utils.Time;

/**
 * Regression tests for Core service-date capture on real initial assignment,
 * retention across midnight and trip transitions, reassignment (including to
 * unknown context), clearing stale context, and GTFS noon-minus-12h epoch math.
 */
public class ServiceDateTrackingTest {

	private static final ZoneId NY = ZoneId.of("America/New_York");

	private static Date nyDate(int year, int month, int day, int hour, int min) {
		return Date.from(ZonedDateTime.of(year, month, day, hour, min, 0, 0, NY).toInstant());
	}

	private static Trip mockMatchedTrip(String tripId, int startSecs, int endSecs,
			StopPath sp0, StopPath sp1) {
		TripPattern pattern = mock(TripPattern.class);
		when(pattern.getStopPath(0)).thenReturn(sp0);
		when(pattern.getStopPath(1)).thenReturn(sp1);
		TravelTimesForStopPath ttsp = mock(TravelTimesForStopPath.class);
		when(ttsp.getStopPathTravelTimeMsec()).thenReturn(60_000);
		TravelTimesForTrip tt = mock(TravelTimesForTrip.class);
		when(tt.getTravelTimesForStopPath(0)).thenReturn(ttsp);
		when(tt.getTravelTimesForStopPath(1)).thenReturn(ttsp);
		when(tt.getTravelTimesForStopPaths()).thenReturn(Arrays.asList(ttsp, ttsp));

		Trip trip = mock(Trip.class);
		when(trip.getId()).thenReturn(tripId);
		when(trip.getStartTime()).thenReturn(startSecs);
		when(trip.getEndTime()).thenReturn(endSecs);
		when(trip.getStopPath(0)).thenReturn(sp0);
		when(trip.getStopPath(1)).thenReturn(sp1);
		when(trip.getTripPattern()).thenReturn(pattern);
		when(trip.getTravelTimes()).thenReturn(tt);
		return trip;
	}

	private static StopPath mockStopPath(VectorWithHeading segment) {
		StopPath sp = mock(StopPath.class);
		when(sp.getSegmentVector(0)).thenReturn(segment);
		when(sp.getSegmentVectors()).thenReturn(Collections.singletonList(segment));
		when(sp.getLength()).thenReturn(segment.length());
		return sp;
	}

	private static Core mockCore(Time time, String serviceId, LocalDate... activeDates) {
		List<LocalDate> active = Arrays.asList(activeDates);
		ServiceUtils serviceUtils = mock(ServiceUtils.class);
		when(serviceUtils.getServiceIdsForDay(any(Date.class))).thenAnswer(inv -> {
			Date d = inv.getArgument(0);
			LocalDate ld = time.getLocalDate(d);
			return active.contains(ld)
					? Collections.singletonList(serviceId)
					: Collections.emptyList();
		});
		when(serviceUtils.getServiceIdsForDay(anyLong())).thenCallRealMethod();
		when(serviceUtils.getServiceIds(any(Date.class))).thenReturn(Collections.singletonList(serviceId));
		Core core = mock(Core.class);
		when(core.getTime()).thenReturn(time);
		when(core.getServiceUtils()).thenReturn(serviceUtils);
		when(core.getDbLogger()).thenReturn(mock(DataDbLogger.class));
		when(core.getDbConfig()).thenReturn(mock(DbConfig.class));
		when(core.getSystemTime()).thenReturn(1_700_000_000_000L);
		when(core.getSystemDate()).thenReturn(new Date(1_700_000_000_000L));
		return core;
	}

	@Test
	public void initialAssignmentAndReassignmentToUnknownContext_viaAvlProcessor() {
		Time time = new Time("America/New_York");
		VectorWithHeading segment = new VectorWithHeading(
				new Location(38.9, -77.0), new Location(38.9, -76.998));
		StopPath sp0 = mockStopPath(segment);
		StopPath sp1 = mockStopPath(segment);

		Trip t2510 = mockMatchedTrip("t-2510", 25 * 3600 + 10 * 60, 26 * 3600, sp0, sp1);
		Block block2510 = TransitFixtures.blockOf("b-2510", "weekday", t2510);

		// Second block uses a serviceId that is not active on any candidate day -> unknown context
		Trip tUnknown = mockMatchedTrip("t-unknown", 10 * 3600, 11 * 3600, sp0, sp1);
		Block blockUnknown = TransitFixtures.blockOf("b-unknown", "inactive-svc", tUnknown);

		Date avl2510Date = nyDate(2026, 11, 17, 1, 15);
		AvlReport avl1 = mock(AvlReport.class);
		when(avl1.getVehicleId()).thenReturn("veh-assign-1");
		when(avl1.getAssignmentId()).thenReturn("b-2510");
		when(avl1.isBlockIdAssignmentType()).thenReturn(true);
		when(avl1.getDate()).thenReturn(avl2510Date);
		when(avl1.getTime()).thenReturn(avl2510Date.getTime());

		VehicleState vs = VehicleStateManager.getInstance().getVehicleState("veh-assign-1");
		vs.unsetBlock(null);
		vs.setMatch(null);
		vs.setAvlReport(avl1);

		SpatialMatch sm1 = new SpatialMatch(avl1.getTime(), block2510, 0, 0, 0, 0.0, 0.0);
		TemporalMatch tm1 = new TemporalMatch(sm1, new TemporalDifference(0));

		Date avlUnknownDate = nyDate(2026, 11, 17, 10, 30);
		AvlReport avl2 = mock(AvlReport.class);
		when(avl2.getVehicleId()).thenReturn("veh-assign-1");
		when(avl2.getAssignmentId()).thenReturn("t-unknown");
		when(avl2.isTripIdAssignmentType()).thenReturn(true);
		when(avl2.getDate()).thenReturn(avlUnknownDate);
		when(avl2.getTime()).thenReturn(avlUnknownDate.getTime());

		SpatialMatch sm2 = new SpatialMatch(avl2.getTime(), blockUnknown, 0, 0, 0, 0.0, 0.0);
		TemporalMatch tm2 = new TemporalMatch(sm2, new TemporalDifference(0));

		BlockAssigner assigner = mock(BlockAssigner.class);
		when(assigner.getBlockAssignment(avl1)).thenReturn(block2510);
		when(assigner.getBlockAssignment(avl2)).thenReturn(blockUnknown);

		TemporalMatcher temporalMatcher = mock(TemporalMatcher.class);
		when(temporalMatcher.getBestTemporalMatchComparedToSchedule(any(), any()))
				.thenReturn(tm1, tm2);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class);
				MockedStatic<BlockAssigner> assignerMock = mockStatic(BlockAssigner.class);
				MockedStatic<SpatialMatcher> spatialMock = mockStatic(SpatialMatcher.class);
				MockedStatic<TemporalMatcher> temporalMock = mockStatic(TemporalMatcher.class)) {
			Core core = mockCore(time, "weekday", LocalDate.of(2026, 11, 16));
			coreMock.when(Core::getInstance).thenReturn(core);
			assignerMock.when(BlockAssigner::getInstance).thenReturn(assigner);
			spatialMock.when(() -> SpatialMatcher.getSpatialMatches(any(), any(), any(), any()))
					.thenReturn(Collections.singletonList(sm1), Collections.singletonList(sm2));
			temporalMock.when(TemporalMatcher::getInstance).thenReturn(temporalMatcher);

			// Real initial assignment captures 2026-11-16 for 25:10 trip at 2026-11-17 01:15
			boolean assigned = AvlProcessor.getInstance().matchVehicleToAssignment(vs);
			assertThat(assigned).isTrue();
			assertThat(vs.getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));
			assertThat(vs.getMatch().getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));

			// Reassignment to an unknown context clears prior service date rather than retaining it
			vs.setAvlReport(avl2);
			boolean reassigned = AvlProcessor.getInstance().matchVehicleToAssignment(vs);
			assertThat(reassigned).isTrue();
			assertThat(vs.getServiceDate()).isNull();
			assertThat(vs.getMatch().getServiceDate()).isNull();
		}
	}

	@Test
	public void continuedMatchingInAvlProcessor_retainsServiceDateAcrossMidnightAndTripTransition() {
		Time time = new Time("America/New_York");
		VectorWithHeading segment = new VectorWithHeading(
				new Location(38.9, -77.0), new Location(38.9, -76.998));
		StopPath sp0 = mockStopPath(segment);
		StopPath sp1 = mockStopPath(segment);

		Trip t1 = mockMatchedTrip("t1", 19 * 3600 + 30 * 60, 24 * 3600 + 10 * 60, sp0, sp1);
		Trip t2 = mockMatchedTrip("t2", 24 * 3600 + 15 * 60, 25 * 3600 + 30 * 60, sp0, sp1);
		Block block = TransitFixtures.blockOf("b-1930", "weekday", t1, t2);

		VehicleState vs = new VehicleState("veh-cont-1");
		AvlReport avlBeforeMidnight = mock(AvlReport.class);
		when(avlBeforeMidnight.getVehicleId()).thenReturn("veh-cont-1");
		when(avlBeforeMidnight.getDate()).thenReturn(nyDate(2026, 11, 16, 23, 55));
		when(avlBeforeMidnight.getTime()).thenReturn(nyDate(2026, 11, 16, 23, 55).getTime());
		vs.setAvlReport(avlBeforeMidnight);

		SpatialMatch sm1 = new SpatialMatch(
				avlBeforeMidnight.getTime(), block, 0, 0, 0, 0.0, 0.0);
		vs.setMatch(new TemporalMatch(sm1, new TemporalDifference(0), LocalDate.of(2026, 11, 16)));
		vs.setBlock(block, BlockAssignmentMethod.AVL_FEED_BLOCK_ASSIGNMENT, "b-1930", true);

		// Post-midnight fix transitioning to trip index 1 (t2) at 2026-11-17 00:30
		AvlReport avlAfterMidnight = mock(AvlReport.class);
		when(avlAfterMidnight.getVehicleId()).thenReturn("veh-cont-1");
		when(avlAfterMidnight.getDate()).thenReturn(nyDate(2026, 11, 17, 0, 30));
		when(avlAfterMidnight.getTime()).thenReturn(nyDate(2026, 11, 17, 0, 30).getTime());
		vs.setAvlReport(avlAfterMidnight);

		SpatialMatch sm2 = new SpatialMatch(
				avlAfterMidnight.getTime(), block, 1, 1, 0, 0.0, 0.0);
		TemporalMatch nextMatch = new TemporalMatch(sm2, new TemporalDifference(0));

		TemporalMatcher temporalMatcher = mock(TemporalMatcher.class);
		when(temporalMatcher.getBestTemporalMatch(any(), any())).thenReturn(nextMatch);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class);
				MockedStatic<SpatialMatcher> spatialMock = mockStatic(SpatialMatcher.class);
				MockedStatic<TemporalMatcher> temporalMock = mockStatic(TemporalMatcher.class);
				MockedStatic<RealTimeSchedAdhProcessor> adhMock = mockStatic(RealTimeSchedAdhProcessor.class)) {
			Core core = mockCore(time, "weekday", LocalDate.of(2026, 11, 16));
			coreMock.when(Core::getInstance).thenReturn(core);
			spatialMock.when(() -> SpatialMatcher.getSpatialMatches(vs))
					.thenReturn(Collections.singletonList(sm2));
			temporalMock.when(TemporalMatcher::getInstance).thenReturn(temporalMatcher);
			adhMock.when(() -> RealTimeSchedAdhProcessor.generate(vs))
					.thenReturn(new TemporalDifference(0));

			AvlProcessor.getInstance().matchNewFixForPredictableVehicle(vs);

			assertThat(vs.getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));
			assertThat(vs.getMatch().getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));

			// Clearing stale context via unsetBlock and setMatch(null)
			vs.unsetBlock(BlockAssignmentMethod.ASSIGNMENT_TERMINATED);
			assertThat(vs.getServiceDate()).isNull();
		}
	}

	@Test
	public void timeGetEpochTimeForServiceDate_matchesGtfsNoonMinus12hSemantics() {
		Time time = new Time("America/New_York");

		// Spring-forward: America/New_York, service date 2026-03-07, 27:00 -> 2026-03-08T08:00:00Z (04:00 EDT)
		assertThat(time.getEpochTimeForServiceDate(LocalDate.of(2026, 3, 7), 27 * 3600))
				.isEqualTo(Instant.parse("2026-03-08T08:00:00Z").toEpochMilli());

		// Fall-back: America/New_York, service date 2025-11-02, 01:30 -> 2025-11-02T06:30:00Z (later 01:30 EST)
		assertThat(time.getEpochTimeForServiceDate(LocalDate.of(2025, 11, 2), 90 * 60))
				.isEqualTo(Instant.parse("2025-11-02T06:30:00Z").toEpochMilli());

		// Standard overnight: 25:10:00 on 2026-11-16 -> 2026-11-17 01:10:00 EST
		assertThat(time.getEpochTimeForServiceDate(LocalDate.of(2026, 11, 16), 25 * 3600 + 10 * 60))
				.isEqualTo(nyDate(2026, 11, 17, 1, 10).getTime());
	}

	@SuppressWarnings("unchecked")
	private static <T> T setAutoAssignerConfigValue(String fieldName, T newValue) throws Exception {
		Field configField = AutoBlockAssigner.class.getDeclaredField(fieldName);
		configField.setAccessible(true);
		ConfigValue<T> configValue = (ConfigValue<T>) configField.get(null);
		Field valueField = ConfigValue.class.getDeclaredField("value");
		valueField.setAccessible(true);
		T previous = (T) valueField.get(configValue);
		valueField.set(configValue, newValue);
		return previous;
	}

	@Test
	public void autoAssignerAssignment_usesConfiguredAllowableEarlySecondsAndOutsideWindowRemainsNull()
			throws Exception {
		Time time = new Time("America/New_York");
		VectorWithHeading segment = new VectorWithHeading(
				new Location(38.9, -77.0), new Location(38.9, -76.998));
		StopPath sp0 = mockStopPath(segment);
		StopPath sp1 = mockStopPath(segment);

		Trip trip = mockMatchedTrip("t-auto", 10 * 3600, 11 * 3600, sp0, sp1);
		Block block = TransitFixtures.blockOf("b-auto", "weekday", trip);

		// 09:55 is 300s early: inside non-default 600s window, outside BlocksInfo 0s and default 180s
		Date insideEarlyDate = nyDate(2026, 11, 16, 9, 55);
		AvlReport avlInside = mock(AvlReport.class);
		when(avlInside.getVehicleId()).thenReturn("veh-auto-in");
		when(avlInside.getDate()).thenReturn(insideEarlyDate);
		when(avlInside.getTime()).thenReturn(insideEarlyDate.getTime());

		VehicleState vsInside = VehicleStateManager.getInstance().getVehicleState("veh-auto-in");
		vsInside.unsetBlock(null);
		vsInside.setMatch(null);
		vsInside.setAvlReport(avlInside);

		SpatialMatch smInside = new SpatialMatch(avlInside.getTime(), block, 0, 0, 0, 0.0, 0.0);
		TemporalMatch tmInside = new TemporalMatch(smInside, new TemporalDifference(300_000));

		// 09:45 is 900s early: outside non-default 600s window -> serviceDate must remain null
		Date outsideEarlyDate = nyDate(2026, 11, 16, 9, 45);
		AvlReport avlOutside = mock(AvlReport.class);
		when(avlOutside.getVehicleId()).thenReturn("veh-auto-out");
		when(avlOutside.getDate()).thenReturn(outsideEarlyDate);
		when(avlOutside.getTime()).thenReturn(outsideEarlyDate.getTime());

		VehicleState vsOutside = VehicleStateManager.getInstance().getVehicleState("veh-auto-out");
		vsOutside.unsetBlock(null);
		vsOutside.setMatch(null);
		vsOutside.setAvlReport(avlOutside);

		SpatialMatch smOutside = new SpatialMatch(avlOutside.getTime(), block, 0, 0, 0, 0.0, 0.0);
		TemporalMatch tmOutside = new TemporalMatch(smOutside, new TemporalDifference(900_000));

		BlockAssigner assigner = mock(BlockAssigner.class);
		when(assigner.getBlockAssignment(any())).thenReturn(null);
		when(assigner.getRouteIdAssignment(any())).thenReturn(null);

		Boolean originalEnabled = setAutoAssignerConfigValue("autoAssignerEnabled", Boolean.TRUE);
		Integer originalEarly = setAutoAssignerConfigValue("allowableEarlySeconds", 600);
		try (MockedStatic<Core> coreMock = mockStatic(Core.class);
				MockedStatic<BlockAssigner> assignerMock = mockStatic(BlockAssigner.class);
				MockedConstruction<AutoBlockAssigner> autoAssignerMock = mockConstruction(
						AutoBlockAssigner.class,
						(mock, context) -> {
							VehicleState argVs = (VehicleState) context.arguments().get(0);
							TemporalMatch result = argVs == vsInside ? tmInside : tmOutside;
							when(mock.autoAssignVehicleToBlockIfEnabled()).thenReturn(result);
						})) {
			Core core = mockCore(time, "weekday", LocalDate.of(2026, 11, 16));
			coreMock.when(Core::getInstance).thenReturn(core);
			assignerMock.when(BlockAssigner::getInstance).thenReturn(assigner);

			boolean assignedInside = AvlProcessor.getInstance().matchVehicleToAssignment(vsInside);
			assertThat(assignedInside).isTrue();
			assertThat(vsInside.getAssignmentMethod()).isEqualTo(BlockAssignmentMethod.AUTO_ASSIGNER);
			assertThat(vsInside.getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));
			assertThat(vsInside.getMatch().getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));

			boolean assignedOutside = AvlProcessor.getInstance().matchVehicleToAssignment(vsOutside);
			assertThat(assignedOutside).isTrue();
			assertThat(vsOutside.getAssignmentMethod()).isEqualTo(BlockAssignmentMethod.AUTO_ASSIGNER);
			assertThat(vsOutside.getServiceDate()).isNull();
			assertThat(vsOutside.getMatch().getServiceDate()).isNull();
		} finally {
			setAutoAssignerConfigValue("allowableEarlySeconds", originalEarly);
			setAutoAssignerConfigValue("autoAssignerEnabled", originalEnabled);
		}
	}

	@Test
	public void continuedMatchingInAvlProcessor_retriesNullServiceDateAndPreservesAmbiguousNull()
			throws Exception {
		Time time = new Time("America/New_York");
		VectorWithHeading segment = new VectorWithHeading(
				new Location(38.9, -77.0), new Location(38.9, -76.998));
		StopPath sp0 = mockStopPath(segment);
		StopPath sp1 = mockStopPath(segment);

		Trip t0 = mockMatchedTrip("t-retry-0", 10 * 3600, 10 * 3600 + 30 * 60, sp0, sp1);
		Trip t1 = mockMatchedTrip("t-retry-1", 10 * 3600 + 35 * 60, 11 * 3600 + 30 * 60, sp0, sp1);
		Block block = TransitFixtures.blockOf("b-retry", "weekday", t0, t1);

		// Initially predictable via AUTO_ASSIGNER outside early window -> serviceDate is null
		VehicleState vs = new VehicleState("veh-retry-1");
		Date initDate = nyDate(2026, 11, 16, 9, 45);
		AvlReport avlInit = mock(AvlReport.class);
		when(avlInit.getVehicleId()).thenReturn("veh-retry-1");
		when(avlInit.getDate()).thenReturn(initDate);
		when(avlInit.getTime()).thenReturn(initDate.getTime());
		vs.setAvlReport(avlInit);
		SpatialMatch smInit = new SpatialMatch(avlInit.getTime(), block, 0, 0, 0, 0.0, 0.0);
		vs.setMatch(new TemporalMatch(smInit, new TemporalDifference(900_000)));
		vs.setBlock(block, BlockAssignmentMethod.AUTO_ASSIGNER, "b-retry", true);
		assertThat(vs.getServiceDate()).isNull();

		// Fix 1 at 09:48 (still outside 600s early window) -> remains null
		Date stillEarlyDate = nyDate(2026, 11, 16, 9, 48);
		AvlReport avlStillEarly = mock(AvlReport.class);
		when(avlStillEarly.getVehicleId()).thenReturn("veh-retry-1");
		when(avlStillEarly.getDate()).thenReturn(stillEarlyDate);
		when(avlStillEarly.getTime()).thenReturn(stillEarlyDate.getTime());
		SpatialMatch smStillEarly = new SpatialMatch(avlStillEarly.getTime(), block, 0, 0, 0, 0.0, 0.0);
		TemporalMatch tmStillEarly = new TemporalMatch(smStillEarly, new TemporalDifference(720_000));

		// Fix 2 at 10:40 on later trip (t1) -> now eligible, resolves 2026-11-16
		Date eligibleDate = nyDate(2026, 11, 16, 10, 40);
		AvlReport avlEligible = mock(AvlReport.class);
		when(avlEligible.getVehicleId()).thenReturn("veh-retry-1");
		when(avlEligible.getDate()).thenReturn(eligibleDate);
		when(avlEligible.getTime()).thenReturn(eligibleDate.getTime());
		SpatialMatch smEligible = new SpatialMatch(avlEligible.getTime(), block, 1, 1, 0, 0.0, 0.0);
		TemporalMatch tmEligible = new TemporalMatch(smEligible, new TemporalDifference(0));

		// Ambiguous control: single-trip 00:10-25:30 block active on both Nov 16 and Nov 17
		Trip tAmbig = mockMatchedTrip("t-ambig", 10 * 60, 25 * 3600 + 30 * 60, sp0, sp1);
		Block ambigBlock = TransitFixtures.blockOf("b-ambig", "weekday", tAmbig);
		VehicleState vsAmbig = new VehicleState("veh-retry-ambig");
		Date ambigDate = nyDate(2026, 11, 17, 0, 45);
		AvlReport avlAmbig = mock(AvlReport.class);
		when(avlAmbig.getVehicleId()).thenReturn("veh-retry-ambig");
		when(avlAmbig.getDate()).thenReturn(ambigDate);
		when(avlAmbig.getTime()).thenReturn(ambigDate.getTime());
		vsAmbig.setAvlReport(avlAmbig);
		SpatialMatch smAmbig = new SpatialMatch(avlAmbig.getTime(), ambigBlock, 0, 0, 0, 0.0, 0.0);
		vsAmbig.setMatch(new TemporalMatch(smAmbig, new TemporalDifference(0)));
		vsAmbig.setBlock(ambigBlock, BlockAssignmentMethod.AVL_FEED_BLOCK_ASSIGNMENT, "b-ambig", true);
		TemporalMatch tmAmbig = new TemporalMatch(smAmbig, new TemporalDifference(0));

		TemporalMatcher temporalMatcher = mock(TemporalMatcher.class);
		when(temporalMatcher.getBestTemporalMatch(any(), any()))
				.thenReturn(tmStillEarly, tmEligible, tmAmbig);

		Integer originalEarly = setAutoAssignerConfigValue("allowableEarlySeconds", 600);
		try (MockedStatic<Core> coreMock = mockStatic(Core.class);
				MockedStatic<SpatialMatcher> spatialMock = mockStatic(SpatialMatcher.class);
				MockedStatic<TemporalMatcher> temporalMock = mockStatic(TemporalMatcher.class);
				MockedStatic<RealTimeSchedAdhProcessor> adhMock = mockStatic(RealTimeSchedAdhProcessor.class)) {
			Core core = mockCore(time, "weekday",
					LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 17));
			coreMock.when(Core::getInstance).thenReturn(core);
			spatialMock.when(() -> SpatialMatcher.getSpatialMatches(vs))
					.thenReturn(Collections.singletonList(smStillEarly), Collections.singletonList(smEligible));
			spatialMock.when(() -> SpatialMatcher.getSpatialMatches(vsAmbig))
					.thenReturn(Collections.singletonList(smAmbig));
			temporalMock.when(TemporalMatcher::getInstance).thenReturn(temporalMatcher);
			adhMock.when(() -> RealTimeSchedAdhProcessor.generate(any()))
					.thenReturn(new TemporalDifference(0));

			vs.setAvlReport(avlStillEarly);
			AvlProcessor.getInstance().matchNewFixForPredictableVehicle(vs);
			assertThat(vs.getServiceDate()).isNull();
			assertThat(vs.getMatch().getServiceDate()).isNull();

			vs.setAvlReport(avlEligible);
			AvlProcessor.getInstance().matchNewFixForPredictableVehicle(vs);
			assertThat(vs.getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));
			assertThat(vs.getMatch().getServiceDate()).isEqualTo(LocalDate.of(2026, 11, 16));

			AvlProcessor.getInstance().matchNewFixForPredictableVehicle(vsAmbig);
			assertThat(vsAmbig.getServiceDate()).isNull();
			assertThat(vsAmbig.getMatch().getServiceDate()).isNull();
		} finally {
			setAutoAssignerConfigValue("allowableEarlySeconds", originalEarly);
		}
	}

	@Test
	public void activeBlocksShareCalendarLookupsAndIncludeEachBlockOnlyOnce() {
		Time time = new Time("America/New_York");
		LocalDate today = LocalDate.of(2026, 11, 17);
		Core core = mockCore(time, "daily", today.minusDays(1), today, today.plusDays(1));
		when(core.getSystemTime()).thenReturn(nyDate(2026, 11, 17, 0, 15).getTime());
		// 00:15 today is also 24:15 on yesterday's service day.
		Block todayOnly = new Block(1, "today", "daily", 0, 3600, List.of());
		Block overnight = new Block(1, "overnight", "daily", 24 * 3600, 25 * 3600, List.of());
		Block both = new Block(1, "both", "daily", 0, 25 * 3600, List.of());
		Block atEnd = new Block(1, "ended", "daily", 0, 15 * 60, List.of());
		when(core.getDbConfig().getBlocks("daily")).thenReturn(List.of(todayOnly, overnight, both, atEnd));

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			coreMock.when(Core::getInstance).thenReturn(core);
			assertThat(BlocksInfo.getCurrentlyActiveBlocks(null, null, 0, -1))
					.containsExactly(todayOnly, overnight, both);
			verify(core.getServiceUtils(), times(3)).getServiceIdsForDay(any(Date.class));
		}
	}

	@Test
	public void activeBlocksUseTomorrowsServiceAndRespectExclusiveWindowBounds() {
		Time time = new Time("America/New_York");
		Core core = mockCore(time, "tomorrow", LocalDate.of(2026, 11, 18));
		long midnight = nyDate(2026, 11, 18, 0, 0).getTime();
		Block midnightTrip = new Block(1, "midnight", "tomorrow", 0, 3600, List.of());
		Block laterTrip = new Block(1, "later", "tomorrow", 59, 3600, List.of());
		when(core.getDbConfig().getBlocks("tomorrow")).thenReturn(List.of(midnightTrip, laterTrip));

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			coreMock.when(Core::getInstance).thenReturn(core);
			// Half a second before midnight floors to -1, exactly the early limit for laterTrip.
			when(core.getSystemTime()).thenReturn(midnight - 500);
			assertThat(BlocksInfo.getCurrentlyActiveBlocks(null, null, 60, 30))
					.containsExactly(midnightTrip);
			when(core.getSystemTime()).thenReturn(midnight + 30_000);
			assertThat(BlocksInfo.getCurrentlyActiveBlocks(null, null, 60, 30))
					.containsExactly(laterTrip);
		}
	}

	@Test
	public void blocksInfoGetCurrentlyActiveBlocks_springForwardPreviousDayLookupUsesCalendarDateNot24hShift() {
		// 2026-03-08 is spring-forward in America/New_York (02:00 EST -> 03:00 EDT).
		// At 2026-03-09 00:15 EDT (2026-03-09T04:15:00Z):
		// - Subtracting 24 elapsed hours reaches 2026-03-07 23:15 EST (calendar date 2026-03-07).
		// - Agency calendar-date previous day is 2026-03-08 (Sunday).
		// A Sunday-only 24:00-25:00 block (2026-03-09T04:00:00Z to 2026-03-09T05:00:00Z)
		// is active at 00:15 EDT only when BlocksInfo looks up 2026-03-08.
		Time time = new Time("America/New_York");
		Instant at20260309_0015Edt = Instant.parse("2026-03-09T04:15:00Z");
		Trip sundayOvernightTrip = TransitFixtures.tripWithStops("t-sun-2400", "R1", Arrays.asList(
				TransitFixtures.departOnly(24 * 3600),
				TransitFixtures.arriveOnly(25 * 3600)));
		Block sundayOvernightBlock = TransitFixtures.blockOf(
				"b-sun-2400", "sunday", sundayOvernightTrip);

		try (MockedStatic<Core> coreMock = mockStatic(Core.class)) {
			Core core = mockCore(time, "sunday", LocalDate.of(2026, 3, 8));
			when(core.getSystemTime()).thenReturn(at20260309_0015Edt.toEpochMilli());
			when(core.getSystemDate()).thenReturn(Date.from(at20260309_0015Edt));
			when(core.getDbConfig().getBlocks("sunday"))
					.thenReturn(Collections.singletonList(sundayOvernightBlock));
			coreMock.when(Core::getInstance).thenReturn(core);

			long sundayStartOfDayMs = time.getStartOfDay(LocalDate.of(2026, 3, 8)).getTime();
			long minus24hMs = at20260309_0015Edt.toEpochMilli() - Time.DAY_IN_SECS * Time.MS_PER_SEC;
			assertThat(core.getServiceUtils().getServiceIdsForDay(sundayStartOfDayMs))
					.containsExactly("sunday");
			assertThat(core.getServiceUtils().getServiceIdsForDay(minus24hMs)).isEmpty();

			List<Block> activeBlocks = BlocksInfo.getCurrentlyActiveBlocks(null, null, 0, -1);
			assertThat(activeBlocks).containsExactly(sundayOvernightBlock);
		}
	}
}
