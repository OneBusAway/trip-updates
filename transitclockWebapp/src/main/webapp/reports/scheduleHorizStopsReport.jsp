<%-- Displays the schedule for a route--%>
<%@ page import="org.transitclock.utils.web.WebUtils" %>
<%
String agencyId = request.getParameter("a");
if (agencyId == null || agencyId.isEmpty()) {
    response.getWriter().write("You must specify agency in query string (e.g. ?a=mbta)");
    return;
}
pageContext.setAttribute("ajaxDataString", WebUtils.getAjaxDataString(request));
%>
<t:layout>
  <jsp:attribute name="title"><fmt:message key="div.scgedulareport" /></jsp:attribute>
  <jsp:attribute name="head">
  <style>
  .scheduleTitle {
  	font-size: x-large;
  	margin-top: 30px;
  	margin-bottom: 6px;
  	text-align: center;
  }

  .dataTable {
	font-size: 8pt;
    text-align: center;
  }

  .headerCell {
  	font-weight: bold;
  	background-color: #F2F5F7;
  }

  </style>

  <script type="text/javascript" src="https://www.google.com/jsapi"></script>

  <script type="text/javascript">
      function dataReadCallback(jsonData) {
          var titleEl = $('#title');
          var container = $('#scheduleContent').empty();
          var directionLabel = container.data('directionLabel');

	      // Set the title now that have the route name from the API
          titleEl.text(titleEl.data('prefix') + ' ' + jsonData.routeName);

	      // Go through all service classes and directions for route
    	  for (var i=0; i<jsonData.schedule.length; ++i) {
    		  var schedule = jsonData.schedule[i];

    		  // Create title for schedule
    		  $('<div class="scheduleTitle"></div>')
    		      .text(directionLabel + ' ' + schedule.directionId + ', Service: ' + schedule.serviceName)
    		      .appendTo(container);

    		  var table = $('<table class="dataTable"></table>').appendTo(container)[0];

    		  // Create the columns for the header. First column is stop name. And then there
    		  // is one column per trip.
    		  var headerRow = table.insertRow(0);
    		  headerRow.insertCell(0).className = 'headerCell';
    		  for (var j=0; j<schedule.stop.length; ++j) {
    			  var stop = schedule.stop[j];
    			  var headerCell = headerRow.insertCell(j+1);
    			  headerCell.className = 'headerCell';
    			  headerCell.textContent = stop.stopName;
    		  }

    		  // Add data for each row for the schedule. This is a bit complicated
    		  // because the API provides data per trip but want each row in the
    		  // schedule to be for a particular stop for all trips.
    		  for (var tripIdx=0; tripIdx<schedule.timesForTrip.length; ++tripIdx) {
        		  var row = table.insertRow(tripIdx+1);
        		  var timesForTrip = schedule.timesForTrip[tripIdx];

        		  // Add block/trip info to row
                  var tripName = timesForTrip.tripShortName;
                  if (tripName == null)
                      tripName = timesForTrip.tripId;
                  var tripNameTooLong = tripName.length > 6;
                  var rowLabel = tripNameTooLong ?
                      "Block\u00A0" + timesForTrip.blockId : "Trip\u00A0" + tripName;
                  var headerCell = row.insertCell(0);
                  headerCell.className = 'headerCell';
                  headerCell.textContent = rowLabel;

        		  // Add the times for the stop to the row
                  for (var stopIdx=0; stopIdx<timesForTrip.time.length; ++stopIdx) {
                      var time = timesForTrip.time[stopIdx];
                      row.insertCell(stopIdx+1).textContent = time.timeStr ? time.timeStr : '';
                  }
    		  }
    	  }
      }

      $( document ).ready(function() {
    	  $.ajax({
    	      	// The page being requested
    		  	url: apiUrlPrefix + "/command/scheduleHorizStops",
    	      	// Pass in query string parameters to page being requested
    	      	data: {${ajaxDataString}},
    	    	// Needed so that parameters passed properly to page being requested
    	    	traditional: true,
    	        dataType:"json",
				success: dataReadCallback
    	  });
      });

  </script>
  </jsp:attribute>
  <jsp:body>
<fmt:message key="div.scfor" var="scforLabel" />
<fmt:message key="div.ddirection" var="directionLabel" />
<div id="title" data-prefix="<c:out value="${scforLabel}" />"></div>
<div id="scheduleContent" data-direction-label="<c:out value="${directionLabel}" />"></div>
  </jsp:body>
</t:layout>
