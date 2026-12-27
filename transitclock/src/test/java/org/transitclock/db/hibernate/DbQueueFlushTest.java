package org.transitclock.db.hibernate;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

public class DbQueueFlushTest {

	@Test
	public void returnsWhenEverythingIsProcessed() {
		DbQueue.awaitProcessed(new AtomicLong(3), new AtomicLong(3), 0, "Prediction");
	}

	@Test
	public void throwsWithTypeAndCountsWhenQueueDoesNotDrain() {
		IllegalStateException e = assertThrows(IllegalStateException.class,
				() -> DbQueue.awaitProcessed(new AtomicLong(5), new AtomicLong(2), 50,
						"Prediction"));

		assertTrue(e.getMessage().contains("type Prediction"));
		assertTrue(e.getMessage().contains("3 objects outstanding (added=5, processed=2)"));
	}
}
