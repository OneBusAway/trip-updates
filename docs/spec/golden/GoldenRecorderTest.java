package org.transitclock.pipelinetests;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import static org.junit.Assert.assertTrue;

import org.junit.ClassRule;
import org.junit.Test;
import org.transitclock.core.AvlProcessor;
import org.transitclock.core.TemporalDifference;
import org.transitclock.core.TemporalMatch;
import org.transitclock.core.VehicleState;
import org.transitclock.core.dataCache.StopArrivalDepartureCacheFactory;
import org.transitclock.core.dataCache.StopArrivalDepartureCacheKey;
import org.transitclock.core.dataCache.VehicleStateManager;
import org.hibernate.Session;
import org.transitclock.configData.AgencyConfig;
import org.transitclock.db.hibernate.HibernateUtils;
import org.transitclock.db.structs.ArrivalDeparture;
import org.transitclock.db.structs.VehicleEvent;
import org.transitclock.db.structs.AvlReport;
import org.transitclock.db.structs.AvlReport.AssignmentType;
import org.transitclock.db.structs.Block;
import org.transitclock.db.structs.Location;
import org.transitclock.db.structs.Route;
import org.transitclock.db.structs.ScheduleTime;
import org.transitclock.db.structs.StopPath;
import org.transitclock.db.structs.TravelTimesForStopPath;
import org.transitclock.db.structs.Trip;
import org.transitclock.db.structs.TripPattern;
import org.transitclock.ipc.data.IpcArrivalDeparture;
import org.transitclock.ipc.data.IpcPrediction;

/**
 * Recorder: prints the exact values the Java reference produces for a
 * scripted AVL sequence on the WMATA 5A fixture. Kept as a reference, not part
 * of any test suite; see README.md in this directory.
 */
public class GoldenRecorderTest {

	// Some recorded text depends on the host's default locale and time zone. This
	// block must stay above CORE, which loads the classes that read them.
	static {
		Locale.setDefault(Locale.US);
		TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
	}

	@ClassRule
	public static final CoreHarness CORE = CoreHarness.withWmata5A();

	private static final String BLOCK_ID = "SE-08";
	private static final String TRIP_ID = "868588900";

	// Database rows the scenarios produce. Update these when adding a scenario.
	private static final long EXPECTED_EVENTS = 13;
	private static final long EXPECTED_ARRIVALS_DEPARTURES = 19;
	private static final long DATABASE_TIMEOUT_MS = 60_000;

	private static PrintWriter out;

	private static void p(String fmt, Object... args) {
		out.println(String.format(Locale.ROOT, fmt, args));
	}

	@Test
	public void record() throws Exception {
		String path = System.getProperty("golden.out", "target/golden.txt");
		out = new PrintWriter(Files.newBufferedWriter(Paths.get(path)));
		try {
			recordConfig();
			recordSequence();
		} finally {
			out.close();
		}
	}

	private void recordConfig() {
		p("## CONFIG");
		for (Route r : CORE.dbConfig().getRoutes()) {
			p("route id=%s shortName=%s name=%s", r.getId(), r.getShortName(), r.getName());
			for (TripPattern tp : CORE.dbConfig().getTripPatternsForRoute(r.getId())) {
				p("  tripPattern id=%s headsign=%s dir=%s stopPaths=%d length=%.3f",
						tp.getId(), tp.getHeadsign(), tp.getDirectionId(),
						tp.getStopPaths().size(), tp.getLength());
			}
		}
		p("blocks total=%d", CORE.dbConfig().getBlocks().size());

		Trip trip = CORE.dbConfig().getTrip(TRIP_ID);
		p("trip id=%s serviceId=%s startTime=%d endTime=%d headsign=%s dir=%s shape=%s pattern=%s blockId=%s",
				trip.getId(), trip.getServiceId(), trip.getStartTime(), trip.getEndTime(),
				trip.getHeadsign(), trip.getDirectionId(), trip.getShapeId(),
				trip.getTripPattern().getId(), trip.getBlockId());
		Block block = CORE.dbConfig().getBlock(trip.getServiceId(), BLOCK_ID);
		p("block id=%s serviceId=%s startTime=%d endTime=%d trips=%d", block.getId(),
				block.getServiceId(), block.getStartTime(), block.getEndTime(),
				block.getTrips().size());
		int ti = 0;
		for (Trip t : block.getTrips()) {
			p("  blockTrip index=%d id=%s start=%d end=%d pattern=%s", ti++, t.getId(),
					t.getStartTime(), t.getEndTime(), t.getTripPattern().getId());
		}
		for (int i = 0; i < trip.getNumberStopPaths(); i++) {
			StopPath sp = trip.getStopPath(i);
			ScheduleTime st = trip.getScheduleTime(i);
			TravelTimesForStopPath tt = trip.getTravelTimes().getTravelTimesForStopPaths().get(i);
			long sum = 0;
			for (Integer ms : tt.getTravelTimesMsec())
				sum += ms;
			p("stopPath index=%d id=%s stopId=%s gtfsStopSeq=%d length=%.3f segments=%d "
					+ "layover=%b waitStop=%b schedAdhStop=%b breakSec=%d lastInTrip=%b "
					+ "schedArr=%s schedDep=%s",
					i, sp.getId(), sp.getStopId(), sp.getGtfsStopSeq(), sp.getLength(),
					sp.getNumberSegments(), sp.isLayoverStop(), sp.isWaitStop(),
					sp.isScheduleAdherenceStop(), sp.getBreakTimeSec(), sp.isLastStopInTrip(),
					st == null ? null : st.getArrivalTime(),
					st == null ? null : st.getDepartureTime());
			p("  travelTimes segLen=%.3f numSegs=%d firstMs=%d sumMs=%d stopTimeMs=%d howSet=%s",
					tt.getTravelTimeSegmentLength(), tt.getNumberTravelTimeSegments(),
					tt.getTravelTimesMsec().isEmpty() ? -1 : tt.getTravelTimesMsec().get(0),
					sum, tt.getStopTimeMsec(), tt.getHowSet());
			p("  endOfPathLoc lat=%s lon=%s", sp.getStopLocation().getLat(),
					sp.getStopLocation().getLon());
		}
	}

	private static Location lerp(Location a, Location b, double f) {
		return new Location(a.getLat() + (b.getLat() - a.getLat()) * f,
				a.getLon() + (b.getLon() - a.getLon()) * f);
	}

	private static final long BASE = 1466437800000L; // 2016-06-20 11:50:00 EDT

	private static long at(int min, int sec) {
		return BASE + min * 60_000L + sec * 1000L;
	}

	private void recordSequence() throws Exception {
		Trip trip = CORE.dbConfig().getTrip(TRIP_ID);
		Location s0 = trip.getStopPath(0).getStopLocation();
		Location s1 = trip.getStopPath(1).getStopLocation();
		Location s2 = trip.getStopPath(2).getStopLocation();
		Location s3 = trip.getStopPath(3).getStopLocation();
		Location s4 = trip.getStopPath(4).getStopLocation();
		Location v1 = trip.getStopPath(1).getLocations().get(1);
		for (int i = 0; i < trip.getNumberStopPaths(); i++) {
			StringBuilder sb = new StringBuilder();
			for (Location l : trip.getStopPath(i).getLocations())
				sb.append(String.format(Locale.ROOT, " (%s,%s)", l.getLat(), l.getLon()));
			p("stopPathVertices index=%d%s", i, sb);
		}

		// E0: first report mid-trip, no earlier report, block held by no vehicle
		run("golden-E0", new Object[][] { { at(25, 0), lerp(s1, s2, 0.45) },
				{ at(39, 57), s2 } });
		// A: on-schedule run of the whole trip to the end of the block
		run("golden-A", new Object[][] {
				{ at(0, 0), s0 }, { at(5, 0), s0 }, { at(9, 0), v1 }, { at(13, 0), s1 },
				{ at(25, 0), lerp(s1, s2, 0.45) }, { at(39, 57), s2 },
				{ at(46, 0), lerp(s2, s3, 0.5) }, { at(52, 50), s3 }, { at(53, 0), s4 },
				{ at(54, 0), s4 } });
		// B: reaches stop 3 fifteen minutes early, then is still there at the scheduled time
		run("golden-B", new Object[][] {
				{ at(5, 0), s0 }, { at(13, 0), s1 }, { at(25, 0), s2 }, { at(39, 57), s2 } });
		// C: runs six minutes late
		run("golden-C", new Object[][] {
				{ at(5, 0), s0 }, { at(11, 0), s0 }, { at(19, 0), s1 },
				{ at(31, 0), lerp(s1, s2, 0.45) } });
		// D: a report far from the route after a good match, then back on route
		run("golden-D", new Object[][] {
				{ at(5, 0), s0 }, { at(9, 0), new Location(39.05, -77.40) },
				{ at(13, 0), s1 } });
		// E: first report mid-trip while golden-D still holds the block
		run("golden-E", new Object[][] { { at(25, 0), lerp(s1, s2, 0.45) } });
		// F: assignment by trip id instead of block id
		runWith("golden-F", TRIP_ID, AssignmentType.TRIP_ID, new Object[][] {
				{ at(5, 0), s0 }, { at(13, 0), s1 } });

		// The writer is asynchronous. Wait for every expected row, then a little
		// longer in case there are more than expected.
		long deadline = System.currentTimeMillis() + DATABASE_TIMEOUT_MS;
		while (!databaseComplete() && System.currentTimeMillis() < deadline)
			Thread.sleep(250);
		assertTrue("Missing database rows: " + count("VehicleEvent") + " events, "
				+ count("ArrivalDeparture") + " arrivals and departures", databaseComplete());
		Thread.sleep(4000);
		p("## DATABASE");
		try (Session session = HibernateUtils.getSession(AgencyConfig.getAgencyId())) {
			List<VehicleEvent> evs = session.createQuery(
					"from VehicleEvent where vehicleId like 'golden-%' order by vehicleId, time, eventType",
					VehicleEvent.class).getResultList();
			for (VehicleEvent e : evs)
				p("event vehicle=%s time=%d type=%s predictable=%b becameUnpredictable=%b "
						+ "trip=%s block=%s stop=%s desc=%s", e.getVehicleId(),
						e.getTime().getTime(), e.getEventType(), e.isPredictable(),
						e.isBecameUnpredictable(), e.getTripId(), e.getBlockId(), e.getStopId(),
						e.getDescription());
			List<ArrivalDeparture> ads = session.createQuery(
					"from ArrivalDeparture where vehicleId like 'golden-%' order by vehicleId, time, stopPathIndex",
					ArrivalDeparture.class).getResultList();
			for (ArrivalDeparture ad : ads)
				p("dbAD vehicle=%s time=%d avlTime=%d arrival=%b stop=%s gtfsSeq=%d "
						+ "stopPathIndex=%d tripIndex=%d trip=%s schedTime=%s schedAdhMs=%s "
						+ "stopPathLength=%.3f",
						ad.getVehicleId(), ad.getTime(), ad.getAvlTime().getTime(), ad.isArrival(),
						ad.getStopId(), ad.getGtfsStopSequence(), ad.getStopPathIndex(),
						ad.getTripIndex(), ad.getTripId(),
						ad.getScheduledDate() == null ? null : ad.getScheduledDate().getTime(),
						ad.getScheduleAdherence() == null ? null
								: ad.getScheduleAdherence().getTemporalDifference(),
						ad.getStopPathLength());
		}
	}

	private static boolean databaseComplete() {
		return count("VehicleEvent") >= EXPECTED_EVENTS
				&& count("ArrivalDeparture") >= EXPECTED_ARRIVALS_DEPARTURES;
	}

	private static long count(String entity) {
		try (Session session = HibernateUtils.getSession(AgencyConfig.getAgencyId())) {
			return session.createQuery(
					"select count(*) from " + entity + " where vehicleId like 'golden-%'",
					Long.class).getSingleResult();
		}
	}

	private void run(String vehicle, Object[][] steps) {
		runWith(vehicle, BLOCK_ID, AssignmentType.BLOCK_ID, steps);
	}

	private void runWith(String vehicle, String assignmentId, AssignmentType type, Object[][] steps) {
		Trip trip = CORE.dbConfig().getTrip(TRIP_ID);
		p("## SEQUENCE vehicle=%s assignment=%s type=%s", vehicle, assignmentId, type);
		int n = 0;
		for (Object[] step : steps) {
			long t = (Long) step[0];
			Location loc = (Location) step[1];
			CORE.setNow(t);
			AvlReport report = new AvlReport(vehicle, t, loc.getLat(), loc.getLon(),
					Float.NaN, Float.NaN, "test");
			report.setAssignment(assignmentId, type);
			AvlProcessor.getInstance().processAvlReport(report);

			// %s prints the shortest decimal that round-trips, so the inputs are exact
			p("### STEP %s.%d time=%d lat=%s lon=%s", vehicle, ++n, t, loc.getLat(), loc.getLon());
			VehicleState vs = VehicleStateManager.getInstance().getVehicleState(vehicle);
			p("predictable=%b assignmentId=%s assignmentMethod=%s delayed=%b layover=%b waitStop=%b block=%s",
					vs.isPredictable(), vs.getAssignmentId(), vs.getAssignmentMethod(),
					vs.isDelayed(), vs.isLayover(), vs.isWaitStop(),
					vs.getBlock() == null ? null : vs.getBlock().getId());
			TemporalMatch m = vs.getMatch();
			if (m == null) {
				p("match=null");
			} else {
				TemporalDifference td = m.getTemporalDifference();
				p("match trip=%s block=%s tripIndex=%d stopPathIndex=%d segmentIndex=%d "
						+ "distAlongSegment=%.3f distToSegment=%.3f distAlongStopPath=%.3f "
						+ "distRemainingInStopPath=%.3f atStop=%s matchLayover=%b matchWaitStop=%b "
						+ "temporalDiffMs=%s",
						m.getTrip().getId(), m.getBlock().getId(), m.getTripIndex(),
						m.getStopPathIndex(), m.getSegmentIndex(), m.getDistanceAlongSegment(),
						m.getDistanceToSegment(), m.getDistanceAlongStopPath(),
						m.getDistanceRemainingInStopPath(),
						m.getAtStop() == null ? null : m.getAtStop().getStopId(),
						m.isLayover(), m.isWaitStop(),
						td == null ? null : td.getTemporalDifference());
			}
			TemporalDifference adh = vs.getRealTimeSchedAdh();
			p("realTimeSchedAdhMs=%s (%s)", adh == null ? null : adh.getTemporalDifference(), adh);

			List<IpcPrediction> preds = vs.getPredictions();
			p("predictions count=%d", preds == null ? 0 : preds.size());
			if (preds != null) {
				for (IpcPrediction pr : preds) {
					p("  pred trip=%s stop=%s seq=%d arrival=%b time=%d actualTime=%d "
							+ "affectedByWaitStop=%b atEndOfTrip=%b schedBased=%b delayed=%b "
							+ "lateAndSubsequent=%b avlTime=%d creationTime=%d tripStartEpoch=%d delay=%s",
							pr.getTripId(), pr.getStopId(), pr.getGtfsStopSeq(), pr.isArrival(),
							pr.getPredictionTime(), pr.getActualPredictionTime(),
							pr.isAffectedByWaitStop(), pr.isAtEndOfTrip(), pr.isSchedBasedPred(),
							pr.isDelayed(), pr.isLateAndSubsequentTripSoMarkAsUncertain(),
							pr.getAvlTime(), pr.getCreationTime(), pr.getTripStartEpochTime(),
							pr.getDelay());
				}
			}

			List<IpcArrivalDeparture> ads = new ArrayList<>();
			for (int i = 0; i < trip.getNumberStopPaths(); i++) {
				List<IpcArrivalDeparture> h = StopArrivalDepartureCacheFactory.getInstance()
						.getStopHistory(new StopArrivalDepartureCacheKey(
								trip.getStopPath(i).getStopId(), new Date(t)));
				if (h != null)
					for (IpcArrivalDeparture ad : h)
						if (vehicle.equals(ad.getVehicleId()))
							ads.add(ad);
			}
			ads.sort(Comparator.comparing((IpcArrivalDeparture a) -> a.getTime())
					.thenComparing(a -> a.getStopPathIndex())
					.thenComparing(a -> a.isArrival() ? 0 : 1));
			p("stopHistoryCacheEntries count=%d", ads.size());
			for (IpcArrivalDeparture ad : ads) {
				p("  ad stop=%s stopPathIndex=%d arrival=%b time=%d",
						ad.getStopId(), ad.getStopPathIndex(), ad.isArrival(),
						ad.getTime().getTime());
			}
		}
	}
}
