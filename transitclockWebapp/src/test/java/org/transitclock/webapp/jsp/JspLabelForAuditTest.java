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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * Audits JSPs under {@code src/main/webapp} to ensure static {@code <label for="...">}
 * attributes point at an element {@code id} present in the same page.
 */
public class JspLabelForAuditTest {

	private static final Path WEBAPP_ROOT = Paths.get("src/main/webapp");

	private static final Pattern LABEL_FOR = Pattern.compile(
			"<label[^>]*\\bfor\\s*=\\s*[\"']([^\"']+)[\"']");
	private static final Pattern ELEMENT_ID = Pattern.compile(
			"\\bid\\s*=\\s*[\"']([^\"']+)[\"']");

	@Test
	public void everyStaticLabelForMatchesAnElementIdInSameJsp() throws IOException {
		List<String> mismatches = new ArrayList<>();

		try (Stream<Path> stream = Files.walk(WEBAPP_ROOT)) {
			List<Path> jsps = stream.filter(p -> p.toString().endsWith(".jsp")).toList();
			for (Path jsp : jsps) {
				String content = new String(Files.readAllBytes(jsp), StandardCharsets.UTF_8);
				Set<String> ids = new HashSet<>();
				Matcher idMatcher = ELEMENT_ID.matcher(content);
				while (idMatcher.find()) {
					ids.add(idMatcher.group(1));
				}
				Matcher labelMatcher = LABEL_FOR.matcher(content);
				while (labelMatcher.find()) {
					String target = labelMatcher.group(1);
					if (target.contains("<%=") || target.contains("${")) {
						continue;
					}
					if (!ids.contains(target)) {
						mismatches.add(jsp + ": for=\"" + target + "\"");
					}
				}
			}
		}

		assertThat(mismatches)
				.as("Every <label for=\"...\"> must reference a matching id in the page")
				.isEmpty();
	}
}
