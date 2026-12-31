<%@ tag pageEncoding="UTF-8" body-content="empty" %>
<%@ taglib prefix="t" tagdir="/WEB-INF/tags" %>
<%@ taglib prefix="fmt" uri="jakarta.tags.fmt" %>
<%@ attribute name="allAgencies" required="true" type="java.lang.Boolean" %>
<t:apiCallLayout>
  <jsp:attribute name="title"><fmt:message key="div.SpecifyParameters" /></jsp:attribute>
  <jsp:attribute name="head">
    <link href="../../select2/select2.css" rel="stylesheet"/>
    <script src="../../select2/select2.min.js"></script>

    <link href="../params/reportParams.css" rel="stylesheet"/>

    <script>
      function execute() {
        var latitude = $("#latitude").val();
        var longitude = $("#longitude").val();
        var maxDistance = $("#maxDistance").val();
        var numPreds = $("#numPreds").val();
        var format = $('input:radio[name=format]:checked').val();

        var prefix = ${allAgencies} ? apiUrlPrefixAllAgencies : apiUrlPrefix;
        location.href = prefix + "/command/predictionsByLoc?lat=" + encodeURIComponent(latitude)
          + "&lon=" + encodeURIComponent(longitude)
          + (maxDistance !== "" ? "&maxDistance=" + encodeURIComponent(maxDistance) : "")
          + (numPreds !== "" ? "&numPreds=" + encodeURIComponent(numPreds) : "")
          + "&format=" + encodeURIComponent(format);
      }
    </script>
  </jsp:attribute>
  <jsp:body>
    <div id="title">
      <fmt:message key="div.spfpbla" />
    </div>

    <div id="mainDiv">
      <div class="param">
        <label for="latitude"><fmt:message key="div.lat" /></label>
        <input type="text" id="latitude" size="10" />
      </div>
      <div class="param">
        <label for="longitude"><fmt:message key="div.lon" /></label>
        <input type="text" id="longitude" size="10" />
      </div>
      <div class="param">
        <label for="maxDistance"><fmt:message key="div.md" /></label>
        <input type="text" id="maxDistance" size="10" /> <span class="note"><fmt:message key="div.mdf" /></span>
      </div>
      <div class="param">
        <label for="numPreds"><fmt:message key="div.np" /></label>
        <input type="text" id="numPreds" size="10" /> <span class="note"><fmt:message key="div.dfps" /></span>
      </div>

      <jsp:include page="/reports/params/jsonXmlFormat.jsp" />
      <jsp:include page="/reports/params/submitApiCall.jsp" />
    </div>
  </jsp:body>
</t:apiCallLayout>
