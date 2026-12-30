/* 
 * This file is part of thetransitclock.org
 * 
 * thetransitclock.org is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License (GPL) as published by
 * the Free Software Foundation, either version 3 of the License, or
 * any later version.
 *
 * thetransitclock.org is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with thetransitclock.org .  If not, see <http://www.gnu.org/licenses/>.
 */
package org.transitclock.custom.traccar;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Collection;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.transitclock.avl.BarefootSampleSender;
import org.transitclock.config.IntegerConfigValue;
import org.transitclock.config.StringConfigValue;
import org.transitclock.db.structs.AvlReport;

/**
 * @author Sean Óg Crudden
 * 
 *         This module takes data from traccar and forwards it to a barefoot
 *         server instances to have it map matched to a GTFS route.
 * 
 *         The BarefootAVLModule should be configured with this module to read
 *         the adjusted AVL from the barefoot server for processing by
 *         TheTransitClock.
 */
public class TraccarBarefootAVLModule extends TraccarAVLModule {
	private static final Logger logger = LoggerFactory.getLogger(TraccarBarefootAVLModule.class);

	private static IntegerConfigValue barefootPort = new IntegerConfigValue("transitclock.avl.barefoot.port", 1235,
			"This is the port of the barefoot server to send samples to.");

	private static StringConfigValue barefootServer = new StringConfigValue("transitclock.avl.barefoot.server",
			"127.0.0.1", "This is the server that is running the barefoot service.");

	private long droppedSamples;

	public TraccarBarefootAVLModule(String agencyId) throws Throwable {
		super(agencyId);
	}

	@Override
	protected void forwardAvlReports(Collection<AvlReport> avlReportsReadIn) {
		for (AvlReport report : avlReportsReadIn) {
			if (Thread.currentThread().isInterrupted()) {
				return;
			}
			sendUpdate(report);
		}
	}

	InetSocketAddress trackerAddress() {
		return new InetSocketAddress(barefootServer.getValue(), barefootPort.getValue());
	}

	public void sendUpdate(AvlReport avlReport) {
		try {
			BarefootSampleSender.sendSample(trackerAddress(), avlReport);
			if (droppedSamples > 0) {
				logger.info("Barefoot recovered after {} dropped samples", droppedSamples);
				droppedSamples = 0;
			}
		} catch (IOException e) {
			// A tracker outage can affect every vehicle in every poll.
			if (++droppedSamples == 1) {
				logger.warn("Dropping samples for Barefoot at {}:{} ({})",
						barefootServer.getValue(), barefootPort.getValue(), e.toString());
			}
		} catch (RuntimeException e) {
			logger.error("Problem when sending samples to barefoot.", e);
		}
	}
}
