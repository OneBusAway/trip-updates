package org.transitclock.db.hibernate;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicLong;

import org.hibernate.HibernateException;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.Transaction;
import org.junit.Test;
import org.mockito.MockedStatic;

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

	@Test
	public void throwsWhenObjectsFailedToWrite() {
		IllegalStateException e = assertThrows(IllegalStateException.class,
				() -> DbQueue.checkFailures(2, "Prediction"));

		assertTrue(e.getMessage().contains("type Prediction failed to write 2 objects"));
	}

	@Test
	public void flushThrowsOnceWhenAWriteFails() {
		SessionFactory factory = mock(SessionFactory.class);
		Session session = mock(Session.class);
		when(factory.openSession()).thenReturn(session);
		when(session.beginTransaction()).thenReturn(mock(Transaction.class));
		doThrow(new HibernateException("bad row")).when(session).save(any());

		try (MockedStatic<HibernateUtils> utils = mockStatic(HibernateUtils.class)) {
			utils.when(() -> HibernateUtils.getSessionFactory("test"))
					.thenReturn(factory);
			utils.when(() -> HibernateUtils.getRootCause(any()))
					.thenAnswer(i -> i.getArgument(0));
			DbQueue<Object> queue = new DbQueue<Object>("test", true, false, "Object");

			queue.add(new Object());

			IllegalStateException e =
					assertThrows(IllegalStateException.class, queue::flush);
			assertTrue(e.getMessage().contains("failed to write 1 objects"));
			// Already reported, so a second flush succeeds
			queue.flush();
		}
	}
}
