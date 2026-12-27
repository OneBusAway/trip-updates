package org.transitclock.db.webstructs;

import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ApiKeyGenerationTest {

	@Test
	public void keysAreRandomHexThatFitsTheColumn() {
		String first = ApiKeyManager.generateKey();
		String second = ApiKeyManager.generateKey();

		assertTrue(first.matches("[0-9a-f]{16}"));
		assertNotEquals(first, second);
	}
}
