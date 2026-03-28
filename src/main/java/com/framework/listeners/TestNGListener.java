package com.framework.listeners;

import com.aventstack.extentreports.MediaEntityBuilder;
import com.aventstack.extentreports.Status;
import com.framework.config.ConfigManager;
import com.framework.config.EnvironmentConfig;
import com.framework.utils.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.testng.*;

import java.util.Arrays;

/**
 * TestNGListener - Hooks into the full TestNG lifecycle to:
 *
 *  1. Extent Reports
 *       - Creates a report node per test with ENV + URL info
 *       - Embeds Base64 screenshot inline on failure
 *
 *  2. Azure DevOps — three levels of update on every test:
 *       a) Test Run Result  → outcome, duration, error message
 *       b) Test Case        → outcome updated on the linked Test Plan test point
 *       c) Screenshot       → attached to the Test Run Result on failure
 *
 * Registered via:
 *   a) testng.xml  <listener class-name="...TestNGListener"/>
 *   b) @Listeners(TestNGListener.class) on BaseTest (fallback for IDE runs)
 */
public class TestNGListener implements ITestListener, ISuiteListener {

    private static final Logger logger   = LogManager.getLogger(TestNGListener.class);
    private static final ConfigManager   config = ConfigManager.getInstance();
    private static final EnvironmentConfig envCfg = EnvironmentConfig.getInstance();

    private static AzureDevOpsClient azureClient;

    // =========================================================================
    // ISuiteListener — one Azure run per suite execution
    // =========================================================================

    @Override
    public void onStart(ISuite suite) {
        logger.info("========== Suite Started: {} | ENV: {} ==========",
                suite.getName(), envCfg.getActiveEnv().toUpperCase());

        if (config.isAzureEnabled()) {
            azureClient = new AzureDevOpsClient();
            String runName = config.getAzureTestRunName()
                    + " [" + envCfg.getActiveEnv().toUpperCase() + "] - " + suite.getName();
            int runId = azureClient.createTestRun(runName, config.getAzureTestPlanId());
            if (runId == -1) {
                logger.warn("⚠ Azure test run creation failed — results will not be pushed.");
            }
        }
    }

    @Override
    public void onFinish(ISuite suite) {
        logger.info("========== Suite Finished: {} ==========", suite.getName());
        ExtentReportManager.flush();

        if (config.isAzureEnabled() && azureClient != null) {
            azureClient.completeTestRun();
            logger.info("✅ Azure DevOps test run marked Completed.");
        }
    }

    // =========================================================================
    // ITestListener — per-test hooks
    // =========================================================================

    @Override
    public void onTestStart(ITestResult result) {
        String testName = resolveTestName(result);
        logger.info("▶  START  : {}", testName);

        ExtentReportManager.createTest(testName, descriptionOf(result));
        ExtentReportManager.getTest()
                .assignCategory(result.getTestClass().getRealClass().getSimpleName());
        ExtentReportManager.getTest().log(Status.INFO,
                "ENV: " + envCfg.getActiveEnv().toUpperCase()
                + " | URL: " + envCfg.getBaseUrl());
    }

    @Override
    public void onTestSuccess(ITestResult result) {
        long   ms   = duration(result);
        String name = resolveTestName(result);
        logger.info("✅ PASSED  : {} ({}ms)", name, ms);

        ExtentReportManager.getTest().pass("Test PASSED ✅  (" + ms + " ms)");

        if (config.isAzureEnabled() && azureClient != null) {
            // Updates: run result + test case outcome (no screenshot needed)
            azureClient.updateResultByTitle(name, "Passed", null, ms);
        }
    }

    @Override
    public void onTestFailure(ITestResult result) {
        long   ms   = duration(result);
        String name = resolveTestName(result);
        String err  = errorOf(result);
        logger.error("❌ FAILED  : {} | {}", name, err);

        // --- Capture screenshot ---
        String screenshotB64 = null;
        try {
            var driver = DriverManager.getDriver();
            if (driver != null) {
                screenshotB64 = ScreenshotUtil.captureBase64(driver);
                if (screenshotB64 != null) {
                    // Embed in Extent Report inline
                    ExtentReportManager.getTest().fail(
                            "Test FAILED ❌  (" + ms + " ms) — " + err,
                            MediaEntityBuilder
                                    .createScreenCaptureFromBase64String(screenshotB64)
                                    .build()
                    );
                } else {
                    ExtentReportManager.getTest().fail("Test FAILED ❌  — " + err);
                }
            }
        } catch (Exception ignored) {
            ExtentReportManager.getTest().fail("Test FAILED ❌  — " + err);
        }

        if (result.getThrowable() != null) {
            ExtentReportManager.getTest().fail(result.getThrowable());
        }

        if (config.isAzureEnabled() && azureClient != null) {
            // Updates:
            //   1. Test Run Result   → outcome=Failed, errorMessage, durationMs
            //   2. Test Case         → outcome on the Test Plan test point
            //   3. Screenshot        → attached to the Test Run Result
            azureClient.updateResultByTitle(name, "Failed", err, ms, screenshotB64);
        }
    }

    @Override
    public void onTestSkipped(ITestResult result) {
        long   ms   = duration(result);
        String name = resolveTestName(result);
        logger.warn("⏭  SKIPPED : {}", name);

        ExtentReportManager.getTest().skip("Test SKIPPED ⏭");
        if (result.getThrowable() != null) {
            ExtentReportManager.getTest().skip(result.getThrowable());
        }

        if (config.isAzureEnabled() && azureClient != null) {
            azureClient.updateResultByTitle(name, "NotExecuted", null, ms);
        }
    }

    @Override
    public void onTestFailedButWithinSuccessPercentage(ITestResult result) {
        ExtentReportManager.getTest().warning("Failed within acceptable success percentage.");
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    /**
     * Resolves the display name used for both Extent Report and Azure DevOps lookup.
     *
     * Regular test  → "TC-101 - Valid Login - Admin user"   (from @Test testName)
     * DataProvider  → "TC-106 - Data-driven Login - All roles [ADMIN, qa-admin@..., ***]"
     *
     * The testName attribute maps 1:1 to the Azure DevOps Test Case title.
     */
    private String resolveTestName(ITestResult result) {
        String explicit = result.getMethod().getTestName();
        String base     = (explicit != null && !explicit.isBlank())
                ? explicit
                : result.getTestClass().getRealClass().getSimpleName() + " - " + result.getName();

        Object[] params = result.getParameters();
        if (params != null && params.length > 0) {
            String paramStr = Arrays.stream(params)
                    .map(p -> {
                        String s = String.valueOf(p);
                        // Mask anything that looks like a password
                        return (s.length() > 6 && s.matches(".*[@#!$].*")) ? "***" : s;
                    })
                    .reduce((a, b) -> a + ", " + b)
                    .orElse("");
            return base + " [" + paramStr + "]";
        }
        return base;
    }

    private String descriptionOf(ITestResult result) {
        try {
            var ann = result.getMethod()
                    .getConstructorOrMethod()
                    .getMethod()
                    .getAnnotation(org.testng.annotations.Test.class);
            return (ann != null && !ann.description().isEmpty()) ? ann.description() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private long duration(ITestResult result) {
        return result.getEndMillis() - result.getStartMillis();
    }

    private String errorOf(ITestResult result) {
        return result.getThrowable() != null
                ? result.getThrowable().getMessage() : "Unknown error";
    }
}
