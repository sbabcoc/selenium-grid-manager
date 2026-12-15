package com.nordstrom.automation.selenium.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Type;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.openqa.selenium.json.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nordstrom.automation.selenium.SeleniumConfig;

/**
 * This class provisions an Android device for the <b>UiAutomator2</b> engine of <b>Appium</b>.
 * <p>
 * The UiAutomator2 plug-in applies {@code skipServerInstallation} and {@code skipDeviceInitialization} as Appium
 * launch-time default capabilities, which eliminates per-session install overhead, but also prevents Appium from
 * replacing the server and settings apps on the device after the driver has been upgraded. This class closes that
 * gap: it compares the versions of the apps installed on the target device with the versions shipped by the
 * installed {@code appium-uiautomator2-driver}, and if any app is missing or differs, it lets Appium install the
 * matching apps by acquiring and immediately releasing a throwaway session with both skip flags turned off.
 * <ul>
 *     <li>{@code io.appium.uiautomator2.server}: {@code versionName} must equal the version of the driver's
 *         {@code appium-uiautomator2-server} package</li>
 *     <li>{@code io.appium.uiautomator2.server.test}: must be installed (it reports no {@code versionName})</li>
 *     <li>{@code io.appium.settings}: {@code versionName} must equal the version of the driver's
 *         {@code io.appium.settings} package</li>
 * </ul>
 * The target device is the first device listed by {@code adb devices}, which matches Appium's own selection when
 * no {@code udid} is specified. The {@code adb} binary is taken from {@code ANDROID_HOME} (or
 * {@code ANDROID_SDK_ROOT}) if defined; otherwise from the system path. Driver package versions are read from
 * {@code APPIUM_HOME} (default: {@code ~/.appium}).
 *
 * @since [next-major]
 */
public final class UiAutomator2Provisioner {

    private static final Logger LOGGER = LoggerFactory.getLogger(UiAutomator2Provisioner.class);

    private static final String DRIVER_PACKAGE = "appium-uiautomator2-driver";
    private static final String SERVER_APP = "io.appium.uiautomator2.server";
    private static final String SERVER_TEST_APP = "io.appium.uiautomator2.server.test";
    private static final String SETTINGS_APP = "io.appium.settings";
    private static final String SERVER_NPM_PACKAGE = "appium-uiautomator2-server";
    private static final String SETTINGS_NPM_PACKAGE = "io.appium.settings";

    private static final Pattern DEVICE_LINE = Pattern.compile("^(\\S+)\\s+device$");
    private static final Pattern VERSION_NAME = Pattern.compile("versionName=(\\S+)");
    private static final int SYSTEM_PORT = 8200;

    // org.openqa.selenium.json.Json.MAP_TYPE — present identically in both Selenium 3 and 4
    private static final Type MAP_TYPE = Json.MAP_TYPE;

    // guards concurrent provisioning requests against redundant/racing installs
    private static final Object PROVISION_LOCK = new Object();

    private UiAutomator2Provisioner() {
        throw new AssertionError("UiAutomator2Provisioner is a static utility class that cannot be instantiated");
    }

    /**
     * Ensure that the UiAutomator2 server and settings apps on the target device match the installed driver,
     * installing them via the specified Appium server if they don't.
     *
     * @param appiumUrl base {@link URL} of the Appium server (its {@code /session} endpoint is used for install)
     * @return {@code true} if the device was already provisioned or was provisioned successfully;
     *         {@code false} if no device was found or provisioning failed
     */
    public static boolean provision(final URL appiumUrl) {
        Objects.requireNonNull(appiumUrl, "[appiumUrl] must be non-null");
        synchronized (PROVISION_LOCK) {
            String serial;
            try {
                serial = resolveTargetDevice();
            } catch (IOException e) {
                LOGGER.warn("Unable to list Android devices; skipping UiAutomator2 provisioning", e);
                return false;
            }
            if (serial == null) {
                LOGGER.warn("No Android device found; skipping UiAutomator2 provisioning");
                return false;
            }

            String reason = checkProvisioned(serial);
            if (reason == null) {
                LOGGER.info("Device '{}' already provisioned for UiAutomator2", serial);
                return true;
            }

            LOGGER.info("Provisioning device '{}' for UiAutomator2: {}", serial, reason);
            return installViaSession(serial, appiumUrl);
        }
    }

    /**
     * Determine whether the specified device is provisioned for the installed UiAutomator2 driver.
     *
     * @param serial ADB serial of the target device
     * @return {@code null} if provisioned; otherwise a description of what's missing or mismatched
     */
    private static String checkProvisioned(final String serial) {
        List<String> problems = new ArrayList<>();
        try {
            List<String> installed = getInstalledPackages(serial);
            for (String app : Arrays.asList(SERVER_APP, SERVER_TEST_APP, SETTINGS_APP)) {
                if (!installed.contains(app)) {
                    problems.add(app + " not installed");
                }
            }
            if (!problems.isEmpty()) {
                return String.join("; ", problems);
            }
            compareVersion(serial, SERVER_APP, SERVER_NPM_PACKAGE, problems);
            compareVersion(serial, SETTINGS_APP, SETTINGS_NPM_PACKAGE, problems);
        } catch (IOException e) {
            LOGGER.warn("Failed querying packages on device '{}'", serial, e);
            problems.add("unable to query device");
        }
        return problems.isEmpty() ? null : String.join("; ", problems);
    }

    /**
     * Compare the installed version of the specified app with the version of the corresponding npm package
     * shipped with the installed UiAutomator2 driver, adding a description to the specified list if they differ.
     *
     * @param serial ADB serial of the target device
     * @param app Android package name of the app
     * @param npmPackage name of the npm package that ships the app
     * @param problems list to receive a description of the mismatch
     * @throws IOException if an I/O error occurs
     */
    private static void compareVersion(final String serial, final String app, final String npmPackage,
            final List<String> problems) throws IOException {
        String expected = getShippedVersion(npmPackage);
        if (expected == null) {
            LOGGER.warn("Unable to determine the {} version shipped with {}; checking presence only",
                    npmPackage, DRIVER_PACKAGE);
            return;
        }
        String actual = getInstalledVersion(serial, app);
        if (!expected.equals(actual)) {
            problems.add(app + " " + actual + " (driver ships " + expected + ")");
        }
    }

    /**
     * Get the version of the specified npm package shipped with the installed UiAutomator2 driver.
     *
     * @param npmPackage npm package name
     * @return package version; {@code null} if not found
     */
    private static String getShippedVersion(final String npmPackage) {
        Path appiumHome = getAppiumHome();
        Path[] candidates = {
                appiumHome.resolve(Paths.get("node_modules", DRIVER_PACKAGE, "node_modules", npmPackage,
                        "package.json")),
                appiumHome.resolve(Paths.get("node_modules", npmPackage, "package.json")) };
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                try {
                    String json = new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                    Map<String, Object> parsed = new Json().toType(json, MAP_TYPE);
                    Object version = parsed.get("version");
                    if (version != null) {
                        return version.toString();
                    }
                } catch (IOException | RuntimeException e) {
                    LOGGER.warn("Failed reading {}", candidate, e);
                }
            }
        }
        return null;
    }

    /**
     * Get the path of the Appium home directory, where Appium drivers are installed.
     *
     * @return {@code APPIUM_HOME} if defined; otherwise {@code ~/.appium}
     */
    private static Path getAppiumHome() {
        String appiumHome = System.getenv("APPIUM_HOME");
        if (appiumHome != null && !appiumHome.isEmpty()) {
            return Paths.get(appiumHome);
        }
        return Paths.get(System.getProperty("user.home"), ".appium");
    }

    /**
     * Resolve the ADB target device, matching Appium's own first-in-list selection when more than one device is
     * connected.
     *
     * @return serial of the target device; {@code null} if no device is connected
     * @throws IOException if an I/O error occurs
     */
    private static String resolveTargetDevice() throws IOException {
        List<String> devices = new ArrayList<>();
        for (String line : runAdb("devices")) {
            Matcher m = DEVICE_LINE.matcher(line.trim());
            if (m.matches()) {
                devices.add(m.group(1));
            }
        }
        if (devices.isEmpty()) {
            return null;
        }
        if (devices.size() > 1) {
            LOGGER.warn("Multiple devices detected; provisioning '{}' (first in list, matching Appium selection)",
                    devices.get(0));
        }
        return devices.get(0);
    }

    private static List<String> getInstalledPackages(final String serial) throws IOException {
        List<String> result = new ArrayList<>();
        for (String line : runAdb("-s", serial, "shell", "pm", "list", "packages")) {
            // lines are formatted "package:some.package.name"
            if (line.startsWith("package:")) {
                result.add(line.substring("package:".length()).trim());
            }
        }
        return result;
    }

    private static String getInstalledVersion(final String serial, final String app) throws IOException {
        for (String line : runAdb("-s", serial, "shell", "dumpsys", "package", app)) {
            Matcher m = VERSION_NAME.matcher(line);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    /**
     * Run {@code adb} with the specified arguments and return its output lines.
     *
     * @param args {@code adb} arguments
     * @return output lines (standard output and standard error)
     * @throws IOException if an I/O error occurs
     */
    private static List<String> runAdb(final String... args) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(getAdbPath());
        command.addAll(Arrays.asList(args));
        Process proc = new ProcessBuilder(command).redirectErrorStream(true).start();
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        }
        try {
            proc.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for adb", e);
        }
        return lines;
    }

    /**
     * Get the path of the {@code adb} binary.
     *
     * @return {@code adb} from {@code ANDROID_HOME} or {@code ANDROID_SDK_ROOT} if present; otherwise {@code adb}
     */
    private static String getAdbPath() {
        for (String var : Arrays.asList("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            String sdk = System.getenv(var);
            if (sdk != null && !sdk.isEmpty()) {
                for (String name : Arrays.asList("adb", "adb.exe")) {
                    File adb = Paths.get(sdk, "platform-tools", name).toFile();
                    if (adb.isFile()) {
                        return adb.getAbsolutePath();
                    }
                }
            }
        }
        return "adb";
    }

    /**
     * Install the UiAutomator2 server and settings apps by acquiring and immediately releasing a throwaway Appium
     * session with the install/init skip flags turned off.
     *
     * @param serial ADB serial of the target device
     * @param appiumUrl base {@link URL} of the Appium server
     * @return {@code true} if the session was created successfully
     */
    private static boolean installViaSession(final String serial, final URL appiumUrl) {
        Map<String, Object> alwaysMatch = new LinkedHashMap<>();
        alwaysMatch.put("platformName", "Android");
        alwaysMatch.put("appium:automationName", "UiAutomator2");
        alwaysMatch.put("appium:udid", serial);
        alwaysMatch.put("appium:systemPort", SYSTEM_PORT);
        alwaysMatch.put("appium:appPackage", "com.android.settings");
        alwaysMatch.put("appium:appActivity", ".Settings");
        alwaysMatch.put("appium:skipServerInstallation", false);
        alwaysMatch.put("appium:skipDeviceInitialization", false);

        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("alwaysMatch", alwaysMatch);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("capabilities", capabilities);

        String sessionUrl = appiumUrl.toString().replaceAll("/+$", "") + "/session";
        String sessionId = null;
        try {
            SeleniumConfig config = SeleniumConfig.getConfig();
            String response = postJson(sessionUrl, config.toJson(payload));
            sessionId = extractSessionId(config.fromJson(response, MAP_TYPE));
            if (sessionId == null) {
                LOGGER.error("UiAutomator2 provisioning failed for device '{}': {}", serial, response);
                return false;
            }
            LOGGER.info("UiAutomator2 provisioning session '{}' established for device '{}'", sessionId, serial);
            return true;
        } catch (IOException | RuntimeException e) {
            LOGGER.error("UiAutomator2 provisioning request failed for device '{}'", serial, e);
            return false;
        } finally {
            if (sessionId != null) {
                deleteQuietly(sessionUrl + "/" + sessionId);
            }
        }
    }

    private static String postJson(final String url, final String payload) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload.getBytes(StandardCharsets.UTF_8));
        }
        try (InputStream is = (conn.getResponseCode() < 400) ? conn.getInputStream() : conn.getErrorStream();
                BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            return sb.toString();
        }
    }

    private static void deleteQuietly(final String url) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("DELETE");
            conn.getResponseCode(); // force execution
        } catch (IOException e) {
            LOGGER.warn("Failed to tear down provisioning session at {}", url, e);
        }
    }

    @SuppressWarnings("unchecked")
    private static String extractSessionId(final Map<String, Object> parsed) {
        Object value = parsed.get("value");
        if (value instanceof Map) {
            Object sessionId = ((Map<String, Object>) value).get("sessionId");
            return sessionId != null ? sessionId.toString() : null;
        }
        return null;
    }
}
