package org.transitclock.api.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class WebUtilsApiKeyTest {

	private static final String PROPERTY = "transitclock.apikey";
	private String original;

	@Before
	public void saveProperty() {
		original = System.getProperty(PROPERTY);
		System.clearProperty(PROPERTY);
	}

	@After
	public void restoreProperty() {
		if (original == null) {
			System.clearProperty(PROPERTY);
		} else {
			System.setProperty(PROPERTY, original);
		}
	}

	@Test
	public void returnsConfiguredKey() {
		System.setProperty(PROPERTY, "configured-key");
		assertThat(WebUtils.apiKey()).isEqualTo("configured-key");
	}

	@Test
	public void failsWhenUnset() {
		assertThatThrownBy(WebUtils::apiKey)
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining(PROPERTY);
	}

	@Test
	public void failsWhenEmpty() {
		System.setProperty(PROPERTY, "");
		assertThatThrownBy(WebUtils::apiKey)
				.isInstanceOf(IllegalStateException.class);
	}
}
