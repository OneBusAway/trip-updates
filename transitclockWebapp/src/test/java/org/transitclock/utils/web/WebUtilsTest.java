/*
 * This file is part of Transitime.org
 *
 * Transitime.org is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License (GPL) as published by the
 * Free Software Foundation, either version 3 of the License, or any later
 * version.
 */
package org.transitclock.utils.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Test;

/**
 * Unit tests for {@link WebUtils} escaping, parameter serialization, and
 * numeric parameter parsing helpers.
 */
public class WebUtilsTest {

	@Test
	public void escapeJsString_handlesNullQuotesBackslashAndScriptTag() {
		assertThat(WebUtils.escapeJsString(null)).isEmpty();
		assertThat(WebUtils.escapeJsString("plain text")).isEqualTo("plain text");

		String payload = "a'b\"c\\d\ne</script>\u2028";
		String escaped = WebUtils.escapeJsString(payload);
		assertThat(escaped)
				.contains("\\'")
				.contains("\\\"")
				.contains("\\\\")
				.contains("\\n")
				.contains("\\u003C\\/script\\u003E")
				.doesNotContain("</script>")
				.doesNotContain("<")
				.doesNotContain(">");
	}

	@Test
	public void getAjaxDataString_quotesAndEscapesKeysAndValues() {
		Map<String, String[]> params = new LinkedHashMap<>();
		params.put("a", new String[] { "mbta" });
		params.put("r", new String[] { "1", "2'3\\4" });
		params.put("bad:1,alert(1)//", new String[] { "\"}</script>" });

		String result = WebUtils.getAjaxDataString(requestWithParams(params));

		assertThat(result).isEqualTo(
				"\"a\":[\"mbta\"], "
				+ "\"r\":[\"1\", \"2\\'3\\\\4\"], "
				+ "\"bad:1,alert(1)\\/\\/\":[\"\\\"}\\u003C\\/script\\u003E\"]");
	}

	@Test
	public void getQueryParamsString_urlEncodesNamesAndValues() {
		Map<String, String[]> params = new LinkedHashMap<>();
		params.put("a", new String[] { "mbta" });
		params.put("r", new String[] { "Red", "A&B" });
		params.put("evil\"param", new String[] { "1&x=2" });

		String result = WebUtils.getQueryParamsString(requestWithParams(params));

		assertThat(result).isEqualTo(
				"a=mbta&r=Red,A%26B&evil%22param=1%26x%3D2");
	}

	@Test
	public void parseFiniteDouble_acceptsDefaultsAndRejectsInjections() {
		assertThat(WebUtils.parseFiniteDouble(null, 1.0)).isEqualTo(1.0);
		assertThat(WebUtils.parseFiniteDouble("", 4.0)).isEqualTo(4.0);
		assertThat(WebUtils.parseFiniteDouble(" 2.5 ", 1.0)).isEqualTo(2.5);

		assertThatThrownBy(() -> WebUtils.parseFiniteDouble("1;alert(1)//", 1.0))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> WebUtils.parseFiniteDouble("NaN", 1.0))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> WebUtils.parseFiniteDouble("Infinity", 1.0))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	public void scheduleLabels_handleNullsAndOptionalTimes() {
		assertThat(WebUtils.buildScheduleToleranceLabel(null, null))
				.isEqualTo(" min early to  min late");
		assertThat(WebUtils.buildScheduleToleranceLabel("1.0", "4.0"))
				.isEqualTo("1.0 min early to 4.0 min late");
		assertThat(WebUtils.buildScheduleDateRangeLabel("2026-12-27", "3", "", ""))
				.isEqualTo("2026-12-27 (+3 days)");
		assertThat(WebUtils.buildScheduleDateRangeLabel("2026-12-27", "3", "08:00", ""))
				.isEqualTo("2026-12-27 (+3 days), 08:00 to 24:00");
		assertThat(WebUtils.buildScheduleDateRangeLabel("2026-12-27", "3", "", "18:00"))
				.isEqualTo("2026-12-27 (+3 days), 00:00 to 18:00");
	}

	private static HttpServletRequest requestWithParams(Map<String, String[]> params) {
		Map<String, String[]> unmodifiable = Collections.unmodifiableMap(params);
		return (HttpServletRequest) Proxy.newProxyInstance(
				WebUtilsTest.class.getClassLoader(),
				new Class<?>[] { HttpServletRequest.class },
				(proxy, method, args) -> {
					if ("getParameterMap".equals(method.getName())) {
						return unmodifiable;
					}
					throw new UnsupportedOperationException("Unexpected call: " + method.getName());
				});
	}
}
