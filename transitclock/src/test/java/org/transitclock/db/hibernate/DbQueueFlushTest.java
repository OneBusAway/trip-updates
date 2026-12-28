package org.transitclock.db.hibernate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.hibernate.HibernateException;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.Transaction;
import org.hibernate.exception.JDBCConnectionException;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.transitclock.utils.Time;

public class DbQueueFlushTest {

	private final Transaction tx = mock(Transaction.class);
	private final Session session = mock(Session.class);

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

	@Test
	public void progressRestartsTheTimeout() {
		AtomicLong processed = new AtomicLong();
		AtomicLong elapsedMillis = new AtomicLong();

		// Progress at 40 ms moves the deadline from 50 to 90 ms. The
		// 80 ms poll should still wait; the 120 ms poll should time out.
		Runnable poll = () -> {
			long now = elapsedMillis.addAndGet(40);
			assertTrue("wait continued past the new deadline", now <= 120);
			if (now == 40)
				processed.incrementAndGet();
		};
		assertThrows(IllegalStateException.class, () -> DbQueue.awaitProcessed(
				new AtomicLong(2), processed, 50, "Prediction",
				() -> TimeUnit.MILLISECONDS.toNanos(elapsedMillis.get()), poll));
		assertEquals(120, elapsedMillis.get());
	}

	@Test
	public void throwsWhenObjectsFailedToWrite() {
		IllegalStateException e = assertThrows(IllegalStateException.class,
				() -> DbQueue.checkFailures(2, "Prediction"));

		assertTrue(e.getMessage().contains("type Prediction failed to write 2 objects"));
	}

	private DbQueue<String> newQueue(int capacity) {
		SessionFactory factory = mock(SessionFactory.class);
		when(factory.openSession()).thenReturn(session);
		when(session.beginTransaction()).thenReturn(tx);
		return new DbQueue<>("test", true, false, "Prediction", factory, capacity);
	}

	@Test
	public void flushThrowsOnceWhenAWriteFails() {
		doThrow(new HibernateException("bad row")).when(tx).commit();
		DbQueue<String> queue = newQueue(10);
		assertTrue(queue.add("bad row"));
		queue.processBatchOfData();

		IllegalStateException e = assertThrows(IllegalStateException.class, queue::flush);
		assertTrue(e.getMessage().contains("failed to write 1 objects"));
		queue.flush();
	}

	@Test
	public void stopsRetryingWhenAConnectionErrorIsFollowedByABadRow() {
		doThrow(new HibernateException("batch failed"))
				.doThrow(new JDBCConnectionException("disconnected", new SQLException()))
				.doThrow(new HibernateException("bad row"))
				.doThrow(new AssertionError("retried a permanent failure"))
				.when(tx).commit();
		DbQueue<String> queue = newQueue(10);
		assertTrue(queue.add("bad row"));
		try (MockedStatic<Time> time = mockStatic(Time.class)) {
			queue.processBatchOfData();
			time.verify(() -> Time.sleep(anyLong()));
		}
		verify(tx, times(3)).commit();
		assertThrows(IllegalStateException.class, queue::flush);
	}

	@Test
	public void closeFailureDoesNotReplayACommittedBatch() {
		doThrow(new HibernateException("close failed")).doNothing().when(session).close();
		DbQueue<String> queue = newQueue(10);
		assertTrue(queue.add("good row"));
		queue.processBatchOfData();
		queue.flush();

		verify(tx).commit();
	}

	@Test
	public void flushReportsRejectedWritesWhenTheQueueIsFull() {
		DbQueue<String> queue = newQueue(1);
		assertTrue(queue.add("accepted"));
		assertFalse(queue.add("rejected"));
		queue.processBatchOfData();

		IllegalStateException e = assertThrows(IllegalStateException.class, queue::flush);
		assertTrue(e.getMessage().contains("failed to write 1 objects"));
		queue.flush();
	}
}
