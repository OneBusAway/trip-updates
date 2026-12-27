/*
 * This file is part of Transitime.org
 * 
 * Transitime.org is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License (GPL) as published by
 * the Free Software Foundation, either version 3 of the License, or
 * any later version.
 *
 * Transitime.org is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Transitime.org .  If not, see <http://www.gnu.org/licenses/>.
 */

package org.transitclock.utils.web;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.apache.commons.lang3.StringEscapeUtils;

/**
 *
 *
 * @author SkiBu Smith
 *
 */
public class WebUtils {

    /********************** Member Functions **************************/

    /**
     * Escapes a string so it can be safely embedded inside a single- or
     * double-quoted JavaScript string literal inside an HTML {@code <script>}
     * block.
     *
     * @param value raw text (may be {@code null})
     * @return escaped JavaScript string content, or {@code ""} when {@code null}
     */
    public static String escapeJsString(String value) {
        if (value == null) {
            return "";
        }
        return StringEscapeUtils.escapeEcmaScript(value)
                .replace("<", "\\u003C")
                .replace(">", "\\u003E");
    }

    /**
     * Parses an optional parameter as a finite double, returning
     * {@code defaultValue} when the value is {@code null} or empty.
     *
     * @param value raw parameter string
     * @param defaultValue value to return when absent/empty
     * @return parsed finite double
     * @throws IllegalArgumentException if non-empty and not a finite number
     */
    public static double parseFiniteDouble(String value, double defaultValue) {
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        try {
            double parsed = Double.parseDouble(value.trim());
            if (!Double.isFinite(parsed)) {
                throw new IllegalArgumentException("Parameter must be a finite number.");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Parameter must be a finite number.", e);
        }
    }

    /**
     * Builds the plain-text schedule adherence tolerance label for report subtitles.
     */
    public static String buildScheduleToleranceLabel(String allowableEarly, String allowableLate) {
        String early = allowableEarly == null ? "" : allowableEarly;
        String late = allowableLate == null ? "" : allowableLate;
        return early + " min early to " + late + " min late";
    }

    /**
     * Builds the plain-text date/time range label for schedule adherence subtitles.
     */
    public static String buildScheduleDateRangeLabel(
            String beginDate, String numDays, String beginTime, String endTime) {
        String range = (beginDate == null ? "" : beginDate)
                + " (+" + (numDays == null ? "" : numDays) + " days)";
        String begin = beginTime == null ? "" : beginTime;
        String end = endTime == null ? "" : endTime;
        if (!begin.isEmpty() || !end.isEmpty()) {
            if (begin.isEmpty()) {
                begin = "00:00";
            }
            if (end.isEmpty()) {
                end = "24:00";
            }
            range += ", " + begin + " to " + end;
        }
        return range;
    }

    /**
     * Goes through all the request parameters, such as from the query string,
     * and puts them into a String version of a JSON set of key values. This
     * string can be used as the data parameter for a JQuery AJAX call to
     * forward all parameters to the page being requested via AJAX.
     * 
     * @param request
     * @return The parameters to be used as data for an AJAX call
     */
    public static String getAjaxDataString(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        StringBuilder queryStringParams = new StringBuilder();
        Map<String, String[]> paramsMap = request.getParameterMap();
        boolean firstParam = true;
        for (Map.Entry<String, String[]> entry : paramsMap.entrySet()) {
            if (!firstParam) {
                queryStringParams.append(", ");
            }
            firstParam = false;

            queryStringParams.append('"').append(escapeJsString(entry.getKey())).append("\":[");
            String[] paramValues = entry.getValue();
            if (paramValues != null) {
                boolean firstValue = true;
                for (String paramValue : paramValues) {
                    if (!firstValue) {
                        queryStringParams.append(", ");
                    }
                    firstValue = false;

                    queryStringParams.append('"').append(escapeJsString(paramValue)).append('"');
                }
            }
            queryStringParams.append(']');
        }

        return queryStringParams.toString();
    }

    public static String getQueryParamsString(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        StringBuilder queryStringParams = new StringBuilder();
        Map<String, String[]> paramsMap = request.getParameterMap();
        boolean firstParam = true;
        for (Map.Entry<String, String[]> entry : paramsMap.entrySet()) {
            if (!firstParam) {
                queryStringParams.append('&');
            }
            firstParam = false;

            String encodedName = entry.getKey() == null
                    ? ""
                    : URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8);
            queryStringParams.append(encodedName).append('=');
            String[] paramValues = entry.getValue();
            if (paramValues != null) {
                boolean firstValue = true;
                for (String paramValue : paramValues) {
                    if (!firstValue) {
                        queryStringParams.append(',');
                    }
                    firstValue = false;

                    String encodedValue = paramValue == null
                            ? ""
                            : URLEncoder.encode(paramValue, StandardCharsets.UTF_8);
                    queryStringParams.append(encodedValue);
                }
            }
        }

        return queryStringParams.toString();
    }

}
