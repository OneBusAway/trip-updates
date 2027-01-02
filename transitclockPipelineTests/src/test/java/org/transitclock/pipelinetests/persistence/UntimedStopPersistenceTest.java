/*
 * This file is part of Transitime.org
 *
 * Transitime.org is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License (GPL) as published by the
 * Free Software Foundation, either version 3 of the License, or any later
 * version.
 */
package org.transitclock.pipelinetests.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.transitclock.pipelinetests.persistence.PersistenceTestSupport.inSession;
import static org.transitclock.pipelinetests.persistence.PersistenceTestSupport.inSessionWithCommit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.ClassRule;
import org.junit.Test;
import org.transitclock.core.SpatialMatch;
import org.transitclock.db.structs.Block;
import org.transitclock.db.structs.ScheduleTime;
import org.transitclock.db.structs.Trip;
import org.transitclock.db.structs.TripPattern;
import org.transitclock.gtfs.TitleFormatter;
import org.transitclock.gtfs.gtfsStructs.GtfsTrip;
import org.transitclock.ipc.data.IpcActiveBlock;
import org.transitclock.ipc.data.IpcBlock;
import org.transitclock.ipc.data.IpcSchedTime;
import org.transitclock.ipc.data.IpcSchedTimes;
import org.transitclock.ipc.data.IpcSchedule;
import org.transitclock.ipc.data.IpcTrip;
import org.transitclock.pipelinetests.CoreHarness;

/**
 * Persistence round-trip regression for untimed intermediate GTFS stops:
 * persists a {@link Trip} with {@code ScheduleTime(null, null)} entries to
 * HSQL via Hibernate, reloads it in a fresh session, inspects the actual
 * loaded list elements, and exercises
 * {@link SpatialMatch#getMatchAtNextStopWithScheduleTime()} against the
 * reloaded schedule values.
 */
public class UntimedStopPersistenceTest {

	@ClassRule
	public static final CoreHarness CORE = CoreHarness.withWmata5A();

	@Test
	public void tripWithUntimedStopsRoundTripsAndSupportsNextTimedLookup() {
		Trip template = CORE.dbConfig().getTrips().values().stream()
				.filter(t -> t.getTripPattern() != null
						&& t.getTripPattern().getStopPaths().size() >= 5)
				.findFirst()
				.orElseThrow(() -> new AssertionError(
						"Expected a WMATA 5A trip with at least 5 stop paths"));
		TripPattern pattern = template.getTripPattern();
		int numStops = pattern.getStopPaths().size();

		String tripId = "untimed-rt-" + System.nanoTime();
		int configRev = 999;
		GtfsTrip gtfsTrip = new GtfsTrip(
				template.getRouteId(),
				template.getServiceId(),
				tripId,
				"Untimed Test",
				"UT",
				template.getDirectionId(),
				"untimed-block",
				pattern.getShapeId());
		Trip toSave = new Trip(
				configRev,
				gtfsTrip,
				template.getRouteId(),
				template.getRouteShortName(),
				"Untimed Test",
				new TitleFormatter(null, false));

		List<ScheduleTime> inputTimes = new ArrayList<>(numStops);
		for (int i = 0; i < numStops; i++) {
			if (i == 0) {
				inputTimes.add(new ScheduleTime(28800, 28800));
			} else if (i == 3) {
				inputTimes.add(new ScheduleTime(29700, 29700));
			} else if (i == numStops - 1) {
				inputTimes.add(new ScheduleTime(30000, null));
			} else {
				inputTimes.add(new ScheduleTime(null, null));
			}
		}
		toSave.addScheduleTimes(inputTimes);

		inSessionWithCommit(s -> {
			s.save(toSave);
			return null;
		});

		Trip loaded = inSession(s -> s.createQuery(
				"from Trip t left join fetch t.scheduledTimesList "
						+ "where t.tripId = :tripId and t.configRev = :rev",
				Trip.class)
				.setParameter("tripId", tripId)
				.setParameter("rev", configRev)
				.uniqueResult());

		assertThat(loaded).isNotNull();
		List<ScheduleTime> loadedTimes = loaded.getScheduleTimes();
		assertThat(loadedTimes).hasSize(numStops);

		// Hibernate maps an @Embeddable whose columns are all null to a null
		// element when reloading an @ElementCollection @OrderColumn list.
		assertThat(loaded.getScheduleTime(0)).isNotNull();
		assertThat(loaded.getScheduleTime(0).getTime()).isEqualTo(28800);
		assertThat(loaded.getScheduleTime(1)).isNull();
		assertThat(loaded.getScheduleTime(2)).isNull();
		assertThat(loaded.getScheduleTime(3)).isNotNull();
		assertThat(loaded.getScheduleTime(3).getTime()).isEqualTo(29700);
		for (int i = 4; i < numStops - 1; i++) {
			assertThat(loaded.getScheduleTime(i)).isNull();
		}
		assertThat(loaded.getScheduleTime(numStops - 1)).isNotNull();
		assertThat(loaded.getScheduleTime(numStops - 1).getTime()).isEqualTo(30000);

		// Exercise SpatialMatch.getMatchAtNextStopWithScheduleTime() using the
		// actual Hibernate-loaded Trip and schedule list.
		loaded.setTripPattern(pattern);
		Block block = new Block(
				configRev,
				"untimed-test-block",
				loaded.getServiceId(),
				loaded.getStartTime(),
				loaded.getEndTime(),
				Collections.singletonList(loaded));

		SpatialMatch atFirstUntimed = new SpatialMatch(
				1_700_000_000_000L, block, 0, 1, 0, 0.0, 1.0);
		SpatialMatch nextTimed = atFirstUntimed.getMatchAtNextStopWithScheduleTime();
		assertThat(nextTimed).isNotNull();
		assertThat(nextTimed.getTripIndex()).isEqualTo(0);
		assertThat(nextTimed.getStopPathIndex()).isEqualTo(3);

		SpatialMatch atTrailingUntimed = new SpatialMatch(
				1_700_000_000_000L, block, 0, 4, 0, 0.0, 1.0);
		SpatialMatch nextFrom4 = atTrailingUntimed.getMatchAtNextStopWithScheduleTime();
		assertThat(nextFrom4).isNotNull();
		assertThat(nextFrom4.getStopPathIndex()).isEqualTo(numStops - 1);

		// Exercise IPC trip, block/active-block, and schedule construction
		// from the actual Hibernate-reloaded Trip.
		IpcTrip ipcTrip = new IpcTrip(loaded);
		assertThat(ipcTrip.getScheduleTimes()).hasSize(numStops);
		for (int i = 0; i < numStops; i++) {
			IpcSchedTimes st = ipcTrip.getScheduleTimes().get(i);
			assertThat(st.getStopId()).isEqualTo(pattern.getStopId(i));
			if (i == 0) {
				assertThat(st.getArrivalTime()).isEqualTo(28800);
				assertThat(st.getDepartureTime()).isEqualTo(28800);
			} else if (i == 3) {
				assertThat(st.getArrivalTime()).isEqualTo(29700);
				assertThat(st.getDepartureTime()).isEqualTo(29700);
			} else if (i == numStops - 1) {
				assertThat(st.getArrivalTime()).isEqualTo(30000);
				assertThat(st.getDepartureTime()).isNull();
			} else {
				assertThat(st.getArrivalTime()).isNull();
				assertThat(st.getDepartureTime()).isNull();
			}
		}

		IpcBlock ipcBlock = new IpcBlock(block);
		IpcActiveBlock activeBlock = new IpcActiveBlock(
				ipcBlock, 0, Collections.emptyList(), loaded);
		assertThat(activeBlock.getBlock().getTrips()).hasSize(1);
		assertThat(activeBlock.getBlock().getTrips().get(0).getScheduleTimes())
				.hasSize(numStops);

		List<IpcSchedule> schedules = IpcSchedule.createSchedules(
				loaded.getRoute(), Collections.singletonList(block));
		assertThat(schedules).hasSize(1);
		assertThat(schedules.get(0).getIpcSchedTrips()).hasSize(1);
		List<IpcSchedTime> timetableTimes = schedules.get(0)
				.getIpcSchedTrips().get(0).getSchedTimes();
		assertThat(timetableTimes)
				.extracting(IpcSchedTime::getStopId)
				.containsExactly(
						pattern.getStopId(0),
						pattern.getStopId(3),
						pattern.getStopId(numStops - 1));
		assertThat(timetableTimes)
				.extracting(IpcSchedTime::getTimeOfDay)
				.containsExactly(28800, 29700, 30000);
	}
}
