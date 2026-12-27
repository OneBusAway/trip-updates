/*
 * This file is part of Transitime.org
 *
 * Transitime.org is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License (GPL) as published by the
 * Free Software Foundation, either version 3 of the License, or any later
 * version.
 */
package org.transitclock.webapp.jsp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.Test;

/**
 * Audits every JSP in {@code src/main/webapp} for two ways a missing or
 * mistyped query string parameter turns into a NullPointerException, and so
 * into an HTTP 500 instead of a controlled response. JSPs only run inside
 * Tomcat, which the build never starts, so no other test would notice.
 */
public class JspRequestParameterAuditTest {

	/** Matches {@code getCachedWebAgency(...)} with a call chained onto it. */
	private static final Pattern CHAINED_AGENCY_LOOKUP = Pattern.compile(
			"getCachedWebAgency\\s*\\([^)]*\\)\\s*\\.");

	/** Matches {@code String name = request.getParameter(}. */
	private static final Pattern PARAMETER = Pattern.compile(
			"String\\s+(\\w+)\\s*=\\s*request\\.getParameter\\(");

	private static final Path WEBAPP_ROOT = Paths.get("src/main/webapp");

	@Test
	public void noJspChainsCallOntoAgencyLookup() throws IOException {
		List<Path> offenders = new ArrayList<>();

		for (Path jsp : jsps()) {
			if (CHAINED_AGENCY_LOOKUP.matcher(read(jsp)).find()) {
				offenders.add(jsp);
			}
		}

		assertThat(offenders)
				.as("JSPs calling a method directly on getCachedWebAgency(), "
						+ "which returns null for an unknown agency; assign it "
						+ "to a local and answer HTTP 400 when it is null")
				.isEmpty();
	}

	@Test
	public void noJspCallsIsEmptyOnUncheckedParameter() throws IOException {
		List<String> offenders = new ArrayList<>();

		for (Path jsp : jsps()) {
			String content = read(jsp);
			Matcher m = PARAMETER.matcher(content);
			while (m.find()) {
				String name = m.group(1);
				// Replaced by "" when absent, so can no longer be null
				if (content.contains(name + " == null ? \"\" : " + name)) {
					continue;
				}
				// Drop the calls that are guarded by a null check. Any that
				// are left throw when the parameter is absent.
				String unguarded = content.replaceAll(
						"\\b" + name + " (!= null && !|== null \\|\\| )"
								+ name + "\\.isEmpty\\(\\)", "");
				if (unguarded.matches("(?s).*\\b" + name + "\\.isEmpty\\(\\).*")) {
					offenders.add(jsp + ": " + name);
				}
			}
		}

		assertThat(offenders)
				.as("JSPs calling isEmpty() on a request parameter without a "
						+ "null check; getParameter() returns null when the "
						+ "parameter is absent")
				.isEmpty();
	}

	private static List<Path> jsps() throws IOException {
		try (Stream<Path> stream = Files.walk(WEBAPP_ROOT)) {
			return stream.filter(p -> p.toString().endsWith(".jsp"))
					.collect(Collectors.toList());
		}
	}

	private static String read(Path p) throws IOException {
		return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
	}
}
