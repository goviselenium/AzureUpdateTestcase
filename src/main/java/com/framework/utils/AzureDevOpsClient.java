package com.framework.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.framework.config.ConfigManager;
import okhttp3.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * AzureDevOpsClient - Full Azure DevOps Test integration.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * WHERE Suite ID and Point ID come from
 * ─────────────────────────────────────────────────────────────────────────────
 *
 *  Azure DevOps Test Plans have this hierarchy:
 *
 *   Test Plan  (has a numeric ID — set in config as azure.test.plan.id)
 *     └── Test Suite  (has a numeric ID — the container grouping Test Cases)
 *           └── Test Point  (has a numeric ID — the INTERSECTION of:
 *                               Test Case + Test Suite + Test Configuration)
 *                 └── Test Case  (the work item, also has a numeric ID)
 *
 *  A "Test Point" is NOT the same as a Test Case.
 *  You update a Test Point's outcome, not the Test Case directly.
 *  One Test Case can appear in multiple suites, creating multiple Test Points.
 *
 *  HOW THIS CODE RESOLVES THEM AUTOMATICALLY:
 *
 *   Step 1 — resolveTestPointInfo(testCaseId)
 *     Calls: GET /test/Plans/{planId}/points?testCaseId={id}
 *     This returns ALL test points for the test case under the plan,
 *     including the suiteId and pointId embedded in the response.
 *     Both values are extracted in a SINGLE API call and cached in
 *     testPointCache to avoid repeated lookups for the same test case.
 *
 *   Step 2 — The cached TestPointInfo(suiteId, pointId) is then used in:
 *     PATCH /testplan/Plans/{planId}/Suites/{suiteId}/TestPoint/{pointId}
 *
 *  HOW TO FIND THEM MANUALLY (for reference / debugging):
 *
 *   Suite ID:
 *     Azure DevOps → Test Plans → your plan → click a Suite
 *     The URL contains: .../_testManagement?planId=X&suiteId=Y
 *     Y is your Suite ID.
 *
 *   Point ID:
 *     Azure DevOps → Test Plans → Suite → click a Test Case row
 *     The URL contains: ...?pointIds=Z
 *     Z is your Point ID.
 *     Alternatively: GET /test/Plans/{planId}/points returns all points
 *     with their IDs listed under "value[].id".
 *
 *   Test Case ID:
 *     This is the work item ID shown in the Test Case title bar, e.g. "#101".
 *     It is also embedded in the Test Run Result response under "testCase.id".
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * Full update flow per test:
 *
 *  updateResultByTitle(title, outcome, error, duration, screenshotB64)
 *    │
 *    ├─ 1. updateRunResult()           PATCH runs/{runId}/results
 *    │       Sets outcome, state, durationInMs, errorMessage on the run result
 *    │
 *    ├─ 2. updateTestCaseOutcome()     PATCH testplan/Plans/{planId}/Suites/{suiteId}/TestPoint/{pointId}
 *    │       Sets the outcome on the test point in the Test Plan
 *    │       On failure → addCommentToTestCase() POST wit/workItems/{tcId}/comments
 *    │
 *    └─ 3. attachScreenshotToResult()  POST test/runs/{runId}/results/{resultId}/attachments
 *            (failures only) Uploads PNG — visible in result's Attachments tab
 *
 * Azure DevOps REST API version: 7.1
 */
public class AzureDevOpsClient {

    private static final Logger logger    = LogManager.getLogger(AzureDevOpsClient.class);
    private static final String API_VER   = "api-version=7.1";
    private static final String API_VER5  = "api-version=5.0";  // attachments endpoint
    private static final MediaType JSON   = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient httpClient;
    private final ObjectMapper mapper;
    private final String orgUrl;
    private final String project;
    private final String authHeader;
    private final int    testPlanId;

    private int testRunId = -1;

    /**
     * Cache: testCaseId → TestPointInfo(suiteId, pointId)
     * Populated lazily on first lookup; avoids double API calls per test case.
     */
    private final Map<Integer, TestPointInfo> testPointCache = new HashMap<>();

    // -------------------------------------------------------------------------
    // Inner class holding the resolved Suite ID + Point ID for one Test Case
    // -------------------------------------------------------------------------
    private static class TestPointInfo {
        final int suiteId;
        final int pointId;

        TestPointInfo(int suiteId, int pointId) {
            this.suiteId = suiteId;
            this.pointId = pointId;
        }

        @Override
        public String toString() {
            return "TestPointInfo{suiteId=" + suiteId + ", pointId=" + pointId + "}";
        }
    }

    // =========================================================================
    // Constructor
    // =========================================================================
    public AzureDevOpsClient() {
        ConfigManager config = ConfigManager.getInstance();
        this.orgUrl      = config.getAzureOrgUrl();
        this.project     = config.getAzureProject();
        this.testPlanId  = config.getAzureTestPlanId();
        String pat       = config.getAzurePat();
        this.authHeader  = "Basic " + Base64.getEncoder()
                .encodeToString((":" + pat).getBytes(StandardCharsets.UTF_8));
        this.httpClient  = new OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build();
        this.mapper = new ObjectMapper();
    }

    // =========================================================================
    // 1. CREATE TEST RUN
    // =========================================================================

    public int createTestRun(String runName, int planId) {
        String url = String.format("%s/%s/_apis/test/runs?%s", orgUrl, project, API_VER);

        ObjectNode body = mapper.createObjectNode();
        body.put("name",         runName);
        body.put("isAutomated",  true);
        body.put("startedDate",  nowIso());
        ObjectNode plan = mapper.createObjectNode();
        plan.put("id", planId);
        body.set("plan", plan);

        try {
            Response resp = post(url, body.toString());
            String   rb   = resp.body().string();
            if (resp.isSuccessful()) {
                testRunId = mapper.readTree(rb).get("id").asInt();
                logger.info("✅ Test Run created. ID={} Name={}", testRunId, runName);
                return testRunId;
            }
            logger.error("❌ createTestRun failed HTTP {}: {}", resp.code(), rb);
        } catch (IOException e) {
            logger.error("❌ createTestRun: {}", e.getMessage());
        }
        return -1;
    }

    // =========================================================================
    // 2. MAIN ENTRY POINT — called by TestNGListener after each test
    // =========================================================================

    /**
     * Full update for a completed test:
     *   a) Updates the Test Run Result (outcome + duration + error)
     *   b) Updates the Test Case outcome in the Test Plan via Test Point
     *   c) Attaches screenshot to the run result (failures only)
     *
     * @param testCaseTitle  Must exactly match the @Test(testName=...) value
     * @param outcome        "Passed" | "Failed" | "NotExecuted" | "Blocked"
     * @param errorMessage   Failure message / stack (null for non-failures)
     * @param durationMs     Test duration in milliseconds
     * @param screenshotB64  Base64 PNG screenshot (null for non-failures)
     */
    public void updateResultByTitle(String testCaseTitle,
                                    String outcome,
                                    String errorMessage,
                                    long   durationMs,
                                    String screenshotB64) {
        if (testRunId == -1) {
            logger.warn("⚠ No active test run. Skipping update for: {}", testCaseTitle);
            return;
        }

        // Resolve the run-result ID and the linked test case work-item ID
        int[] ids      = getResultAndTestCaseId(testCaseTitle);
        int   resultId = ids[0];
        int   tcId     = ids[1];

        if (resultId == -1) {
            logger.warn("⚠ Result not found in run {} for: {}", testRunId, testCaseTitle);
            return;
        }

        // a) Update the Test Run Result
        updateRunResult(resultId, outcome, errorMessage, durationMs);

        // b) Update the Test Point outcome in the Test Plan
        //    (this is what makes the Test Case column in the Plan go green/red)
        if (tcId != -1) {
            updateTestCaseOutcome(tcId, outcome, errorMessage);
        } else {
            logger.warn("⚠ No test case ID found for '{}' — Test Plan not updated", testCaseTitle);
        }

        // c) Attach screenshot to the run result (failures only)
        if ("Failed".equalsIgnoreCase(outcome) && screenshotB64 != null) {
            attachScreenshotToResult(resultId, testCaseTitle, screenshotB64);
        }
    }

    /** Overload for pass / skip — no screenshot needed */
    public void updateResultByTitle(String testCaseTitle, String outcome,
                                    String errorMessage, long durationMs) {
        updateResultByTitle(testCaseTitle, outcome, errorMessage, durationMs, null);
    }

    // =========================================================================
    // 3. UPDATE TEST CASE OUTCOME via Test Point
    // =========================================================================

    /**
     * Updates the outcome on the Test Point that links this Test Case to the
     * Test Plan Suite. This is what makes the "Latest Outcome" column in the
     * Test Plan reflect the automated result.
     *
     * Suite ID and Point ID are resolved automatically via resolveTestPointInfo().
     * See the class-level Javadoc for a full explanation of how they are found.
     */
    public void updateTestCaseOutcome(int testCaseId, String outcome, String errorMessage) {
        // Map run outcomes → test-point outcome values
        String pointOutcome = switch (outcome.toLowerCase()) {
            case "passed"      -> "passed";
            case "failed"      -> "failed";
            case "blocked"     -> "blocked";
            case "notexecuted" -> "notApplicable";
            default            -> "notApplicable";
        };

        // Resolve Suite ID + Point ID in a single cached API call
        TestPointInfo info = resolveTestPointInfo(testCaseId);
        if (info == null) {
            logger.warn("⚠ Cannot update TC {} — no test point found under Plan {}",
                    testCaseId, testPlanId);
            return;
        }

        logger.info("🔍 Resolved for TC {}: suiteId={}, pointId={}",
                testCaseId, info.suiteId, info.pointId);

        // PATCH /testplan/Plans/{planId}/Suites/{suiteId}/TestPoint/{pointId}
        String url = String.format(
                "%s/%s/_apis/testplan/Plans/%d/Suites/%d/TestPoint/%d?%s",
                orgUrl, project, testPlanId, info.suiteId, info.pointId, API_VER);

        ObjectNode body    = mapper.createObjectNode();
        ObjectNode results = mapper.createObjectNode();
        results.put("outcome", pointOutcome);
        body.set("results", results);

        try {
            Response resp = patch(url, body.toString());
            if (resp.isSuccessful()) {
                logger.info("✅ TC {} Test Point {} → outcome='{}' in Suite {} / Plan {}",
                        testCaseId, info.pointId, pointOutcome, info.suiteId, testPlanId);
            } else {
                logger.error("❌ updateTestCaseOutcome HTTP {}: {}",
                        resp.code(), resp.body().string());
            }
        } catch (IOException e) {
            logger.error("❌ updateTestCaseOutcome: {}", e.getMessage());
        }

        // Append failure reason as a comment on the Test Case work item
        if ("failed".equals(pointOutcome) && errorMessage != null) {
            addCommentToTestCase(testCaseId, errorMessage);
        }
    }

    // =========================================================================
    // 4. ATTACH SCREENSHOT TO TEST RUN RESULT
    // =========================================================================

    /**
     * Uploads a Base64-encoded PNG as an attachment on the Test Run Result.
     * Visible in Azure DevOps under: Test Plans → Run → Result → Attachments tab.
     */
    public void attachScreenshotToResult(int resultId, String testCaseTitle, String screenshotB64) {
        String safeName = testCaseTitle.replaceAll("[^a-zA-Z0-9_\\-]", "_");
        String fileName = safeName + "_failure_" + System.currentTimeMillis() + ".png";

        // POST /test/runs/{runId}/results/{resultId}/attachments
        String url = String.format(
                "%s/%s/_apis/test/runs/%d/results/%d/attachments?%s",
                orgUrl, project, testRunId, resultId, API_VER5);

        ObjectNode body = mapper.createObjectNode();
        body.put("attachmentType", "GeneralAttachment");
        body.put("comment",        "Failure screenshot — automated capture");
        body.put("fileName",       fileName);
        body.put("stream",         screenshotB64);   // Base64 string

        try {
            Response resp = post(url, body.toString());
            if (resp.isSuccessful()) {
                logger.info("📎 Screenshot attached to result {} → '{}'", resultId, fileName);
            } else {
                logger.error("❌ attachScreenshot HTTP {}: {}",
                        resp.code(), resp.body().string());
            }
        } catch (IOException e) {
            logger.error("❌ attachScreenshot: {}", e.getMessage());
        }
    }

    // =========================================================================
    // 5. COMPLETE TEST RUN
    // =========================================================================

    public void completeTestRun() {
        if (testRunId == -1) return;
        String url = String.format("%s/%s/_apis/test/runs/%d?%s",
                orgUrl, project, testRunId, API_VER);

        ObjectNode body = mapper.createObjectNode();
        body.put("state",         "Completed");
        body.put("completedDate", nowIso());

        try {
            Response resp = patch(url, body.toString());
            if (resp.isSuccessful()) {
                logger.info("✅ Test Run {} marked Completed.", testRunId);
            } else {
                logger.error("❌ completeTestRun HTTP {}: {}",
                        resp.code(), resp.body().string());
            }
        } catch (IOException e) {
            logger.error("❌ completeTestRun: {}", e.getMessage());
        }
    }

    // =========================================================================
    // PRIVATE HELPERS
    // =========================================================================

    /**
     * Updates the Test Run Result record with outcome, duration, and error.
     */
    private void updateRunResult(int resultId, String outcome,
                                  String errorMessage, long durationMs) {
        String url = String.format("%s/%s/_apis/test/runs/%d/results?%s",
                orgUrl, project, testRunId, API_VER);

        ArrayNode arr    = mapper.createArrayNode();
        ObjectNode result = mapper.createObjectNode();
        result.put("id",            resultId);
        result.put("outcome",       outcome);
        result.put("state",         "Completed");
        result.put("durationInMs",  durationMs);
        result.put("completedDate", nowIso());
        if (errorMessage != null && !errorMessage.isBlank()) {
            String truncated = errorMessage.length() > 1000
                    ? errorMessage.substring(0, 1000) + "..." : errorMessage;
            result.put("errorMessage", truncated);
            result.put("comment",      "Automated failure: " + truncated);
        }
        arr.add(result);

        try {
            Response resp = patch(url, arr.toString());
            if (resp.isSuccessful()) {
                logger.info("✅ Run result {} → outcome='{}'", resultId, outcome);
            } else {
                logger.error("❌ updateRunResult HTTP {}: {}",
                        resp.code(), resp.body().string());
            }
        } catch (IOException e) {
            logger.error("❌ updateRunResult: {}", e.getMessage());
        }
    }

    /**
     * Returns [resultId, testCaseId] from the current Test Run for the given title.
     *
     * resultId   — the run-result record ID (used to update outcome / attach files)
     * testCaseId — the work-item ID of the linked Test Case (used for point lookup)
     *
     * Both are embedded in the GET /test/runs/{runId}/results response.
     * Returns [-1, -1] if no matching result is found.
     */
    private int[] getResultAndTestCaseId(String title) {
        String url = String.format("%s/%s/_apis/test/runs/%d/results?%s",
                orgUrl, project, testRunId, API_VER);
        try {
            Response resp = get(url);
            if (resp.isSuccessful()) {
                JsonNode json = mapper.readTree(resp.body().string());
                for (JsonNode r : json.get("value")) {
                    if (r.get("testCaseTitle").asText().equalsIgnoreCase(title)) {
                        int resultId = r.get("id").asInt();
                        int tcId     = -1;
                        // testCase.id is the work-item ID of the linked Test Case
                        if (r.has("testCase") && r.get("testCase").has("id")) {
                            tcId = r.get("testCase").get("id").asInt();
                        }
                        logger.debug("Resolved resultId={}, testCaseId={} for '{}'",
                                resultId, tcId, title);
                        return new int[]{resultId, tcId};
                    }
                }
            }
        } catch (IOException e) {
            logger.error("❌ getResultAndTestCaseId: {}", e.getMessage());
        }
        return new int[]{-1, -1};
    }

    /**
     * Resolves the Suite ID and Point ID for a given Test Case under the active plan.
     *
     * SINGLE API CALL:  GET /test/Plans/{planId}/points?testCaseId={id}
     *
     * The response contains an array of test points. Each point includes:
     *   - "id"       → the Point ID
     *   - "suite.id" → the Suite ID the test point belongs to
     *
     * Results are cached in testPointCache to avoid repeated API calls
     * for the same test case across multiple test runs in one session.
     *
     * Why one call is enough:
     *   Filtering by testCaseId narrows the result to only points for that
     *   specific Test Case, so suite and point IDs can both be read from
     *   value[0] in a single response.
     */
    private TestPointInfo resolveTestPointInfo(int testCaseId) {
        // Return from cache if already resolved
        if (testPointCache.containsKey(testCaseId)) {
            TestPointInfo cached = testPointCache.get(testCaseId);
            logger.debug("Cache hit for TC {}: {}", testCaseId, cached);
            return cached;
        }

        // GET /test/Plans/{planId}/points?testCaseId={testCaseId}
        String url = String.format(
                "%s/%s/_apis/test/Plans/%d/points?testCaseId=%d&%s",
                orgUrl, project, testPlanId, testCaseId, API_VER);

        try {
            Response resp = get(url);
            if (resp.isSuccessful()) {
                JsonNode json  = mapper.readTree(resp.body().string());
                JsonNode value = json.get("value");

                if (value != null && value.size() > 0) {
                    JsonNode point = value.get(0);

                    // Point ID — the unique identifier of this test point
                    int pointId = point.get("id").asInt();

                    // Suite ID — extracted from the nested "suite" object
                    int suiteId = point.has("suite") && point.get("suite").has("id")
                            ? point.get("suite").get("id").asInt()
                            : testPlanId;  // fallback: root suite ID == plan ID

                    TestPointInfo info = new TestPointInfo(suiteId, pointId);
                    testPointCache.put(testCaseId, info);  // cache for reuse
                    logger.info("🔍 Resolved TC {}: suiteId={}, pointId={}",
                            testCaseId, suiteId, pointId);
                    return info;
                } else {
                    logger.warn("⚠ No test points found for TC {} under Plan {}",
                            testCaseId, testPlanId);
                }
            } else {
                logger.error("❌ resolveTestPointInfo HTTP {}", resp.code());
            }
        } catch (IOException e) {
            logger.error("❌ resolveTestPointInfo: {}", e.getMessage());
        }
        return null;
    }

    /**
     * Appends a failure comment on the Test Case work item.
     * Visible in Azure DevOps Boards under the Test Case work item → Discussion.
     *
     * Uses the Work Items Comments API (preview v3).
     */
    private void addCommentToTestCase(int testCaseId, String errorMessage) {
        String url = String.format(
                "%s/%s/_apis/wit/workItems/%d/comments?api-version=7.1-preview.3",
                orgUrl, project, testCaseId);

        ObjectNode body = mapper.createObjectNode();
        body.put("text", "🔴 <b>Automated test failure</b><br/><pre>" + errorMessage + "</pre>");

        try {
            Response resp = post(url, body.toString());
            if (resp.isSuccessful()) {
                logger.info("💬 Failure comment added to TC work item {}", testCaseId);
            } else {
                logger.warn("⚠ addCommentToTestCase HTTP {} for TC {}",
                        resp.code(), testCaseId);
            }
        } catch (IOException e) {
            logger.warn("⚠ addCommentToTestCase: {}", e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // HTTP helpers
    // -------------------------------------------------------------------------

    private Response get(String url) throws IOException {
        return httpClient.newCall(new Request.Builder()
                .url(url).header("Authorization", authHeader).get().build()).execute();
    }

    private Response post(String url, String body) throws IOException {
        return httpClient.newCall(new Request.Builder()
                .url(url).header("Authorization", authHeader)
                .post(RequestBody.create(body, JSON)).build()).execute();
    }

    private Response patch(String url, String body) throws IOException {
        return httpClient.newCall(new Request.Builder()
                .url(url).header("Authorization", authHeader)
                .patch(RequestBody.create(body, JSON)).build()).execute();
    }

    private String nowIso() {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
                .withZone(ZoneOffset.UTC).format(Instant.now());
    }

    public int getTestRunId() { return testRunId; }
}
