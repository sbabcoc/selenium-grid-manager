package com.nordstrom.automation.selenium.core;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.openqa.grid.common.RegistrationRequest;
import org.openqa.grid.internal.utils.configuration.GridNodeConfiguration;
import org.openqa.selenium.json.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registers PM2-managed <b>Appium</b> servers with a <b>Selenium 3</b> Grid hub.
 * <p>
 * <b>Appium 4</b> removed its built-in Selenium Grid 3 self-registration feature (the {@code --nodeconfig}
 * server argument). This class performs the same registration from the framework side: once an <b>Appium</b>
 * server answers on its {@code /wd/hub/status} endpoint, the node configuration generated for it is posted to
 * the hub's {@code /grid/register} servlet - the same request a Selenium 3 node sends for itself. The hub then
 * proxies sessions to the <b>Appium</b> server and health-checks it directly, exactly as it did for
 * self-registered <b>Appium</b> nodes. Because registration no longer depends on <b>Appium</b> itself, this
 * works with any <b>Appium</b> version.
 *
 * @since 38.5.1
 */
final class AppiumNodeRegistrar {

    private static final Logger LOGGER = LoggerFactory.getLogger(AppiumNodeRegistrar.class);

    /** minimum interval between registration attempts for a given node */
    private static final long RETRY_INTERVAL_MS = 2000;
    /** connect/read timeout for status probes and registration requests */
    private static final int HTTP_TIMEOUT_MS = 2000;

    /** time of last registration attempt, keyed by node endpoint */
    private static final Map<String, Long> LAST_ATTEMPT = new ConcurrentHashMap<>();

    /**
     * Private constructor to prevent instantiation.
     */
    private AppiumNodeRegistrar() {
        throw new AssertionError("AppiumNodeRegistrar is a static utility class that cannot be instantiated");
    }

    /**
     * Register the specified <b>Appium</b> server with the specified hub if the server is ready.
     * <p>
     * This method is intended to be called repeatedly while waiting for the Grid to become ready. It does nothing
     * until the <b>Appium</b> server answers its status endpoint, and it rate-limits registration attempts for each
     * node. The caller is responsible for verifying registration through the hub API.
     *
     * @param hubUrl {@link URL} of Selenium 3 Grid hub
     * @param server {@link AppiumGridServer} to register
     */
    static void registerIfReady(URL hubUrl, AppiumGridServer server) {
        URL nodeUrl = server.getUrl();
        String nodeEndpoint = nodeUrl.getProtocol() + "://" + nodeUrl.getAuthority();

        Long lastAttempt = LAST_ATTEMPT.get(nodeEndpoint);
        long now = System.currentTimeMillis();
        if (lastAttempt != null && (now - lastAttempt) < RETRY_INTERVAL_MS) return;

        // Appium S3 servers are launched with '--base-path /wd/hub'; this is also the hub's health-check path
        if (!isServerReady(nodeEndpoint + "/wd/hub/status")) return;

        Path nodeConfigPath = server.getNodeConfigPath();
        if (nodeConfigPath == null) {
            LOGGER.warn("No node configuration path for Appium server at {}; unable to register with hub {}",
                    nodeEndpoint, hubUrl);
            LAST_ATTEMPT.put(nodeEndpoint, now);
            return;
        }

        LAST_ATTEMPT.put(nodeEndpoint, now);
        try {
            GridNodeConfiguration nodeConfig = GridNodeConfiguration.loadFromJSON(nodeConfigPath.toString());
            // the hub uses [remoteHost] as the proxy ID and as the base for session routing and health checks
            nodeConfig.host = nodeUrl.getHost();
            nodeConfig.port = nodeUrl.getPort();
            nodeConfig.remoteHost = nodeEndpoint;

            String payload = new Json().toJson(new RegistrationRequest(nodeConfig));
            URL registerUrl = new URL(hubUrl.getProtocol(), hubUrl.getHost(), hubUrl.getPort(), "/grid/register");

            int status = post(registerUrl, payload);
            if (status == HttpURLConnection.HTTP_OK) {
                LOGGER.debug("Registered Appium server at {} with hub {}", nodeEndpoint, hubUrl);
            } else {
                LOGGER.warn("Hub {} responded with status {} to registration of Appium server at {}",
                        hubUrl, status, nodeEndpoint);
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Failed registering Appium server at {} with hub {}", nodeEndpoint, hubUrl, e);
        }
    }

    /**
     * Determine if the server at the specified status URL is ready.
     *
     * @param statusUrl server status endpoint
     * @return {@code true} if the status endpoint responded with HTTP 200; otherwise {@code false}
     */
    private static boolean isServerReady(String statusUrl) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(statusUrl).openConnection();
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            int status = conn.getResponseCode();
            drain(conn);
            return status == HttpURLConnection.HTTP_OK;
        } catch (IOException e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Send the specified JSON payload to the specified URL as an HTTP POST request.
     *
     * @param url target URL
     * @param payload JSON payload
     * @return HTTP response status code
     * @throws IOException if an I/O error occurs
     */
    private static int post(URL url, String payload) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload.getBytes(UTF_8));
            }
            int status = conn.getResponseCode();
            drain(conn);
            return status;
        } finally {
            conn.disconnect();
        }
    }

    /**
     * Read and discard the response body of the specified connection.
     *
     * @param conn HTTP connection
     */
    private static void drain(HttpURLConnection conn) {
        try (InputStream in = (conn.getResponseCode() < 400) ? conn.getInputStream() : conn.getErrorStream()) {
            if (in != null) {
                byte[] buffer = new byte[1024];
                while (in.read(buffer) != -1) {
                    // discard
                }
            }
        } catch (IOException ignored) {
            // nothing to do here
        }
    }
}
