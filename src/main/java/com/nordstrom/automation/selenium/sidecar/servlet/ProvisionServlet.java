package com.nordstrom.automation.selenium.sidecar.servlet;

import java.io.IOException;
import java.net.URL;
import java.util.List;

import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nordstrom.automation.selenium.core.UiAutomator2Provisioner;
import com.nordstrom.automation.selenium.sidecar.DefaultSidecarAuthStrategy;
import com.nordstrom.automation.selenium.sidecar.GridRegistry;
import com.nordstrom.automation.selenium.sidecar.GridServerRegistration;
import com.nordstrom.automation.selenium.sidecar.ShutdownMode;
import com.nordstrom.automation.selenium.sidecar.SidecarAuthStrategy;

/**
 * Servlet that handles device provisioning requests for Appium/UiAutomator2 test execution.
 * <p>
 * Accepts POST requests with a {@code hubPort} parameter and a {@code driverName} parameter
 * (e.g. {@code "UiAutomator2"}). Resolves the PM2-registered Appium server for that driver on the
 * specified hub, then delegates to {@link UiAutomator2Provisioner}, which verifies that the
 * UiAutomator2 server and settings apps on the target device match the installed driver and
 * installs them if they don't.
 * <p>
 * Local grids provision UiAutomator2 devices automatically when they start; this endpoint
 * provides a manual trigger (for example, after a device has been reset or replaced).
 * <p>
 * This operation can install/update APKs on the target device, so it requires authorization
 * via {@link SidecarAuthStrategy}, consistent with other state-mutating sidecar servlets
 * (e.g. {@code StopServlet}).
 *
 * @since TBD
 */
@WebServlet(urlPatterns = { SidecarPathName.PROVISION_PATH })
public class ProvisionServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;
    private static final Logger LOGGER = LoggerFactory.getLogger(ProvisionServlet.class);
    private static final SidecarAuthStrategy AUTH = new DefaultSidecarAuthStrategy();

    /**
     * {@inheritDoc}
     */
    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!AUTH.isAuthorized(req, resp)) {
            resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }

        String hubPortParam = req.getParameter("hubPort");
        String driverName = req.getParameter("driverName");
        if (hubPortParam == null || driverName == null) {
            resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        int hubPort = Integer.parseInt(hubPortParam);

        List<GridServerRegistration> matches = GridRegistry.getInstance()
                .getServersByModeAndDriver(hubPort, ShutdownMode.PM2, driverName);
        if (matches.isEmpty()) {
            resp.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            resp.setContentType("text/plain");
            resp.getWriter().println(
                    "No pm2-registered Appium server for driver '" + driverName + "' on hub port " + hubPort);
            return;
        }
        if (matches.size() > 1) {
            LOGGER.warn("Multiple pm2 servers for driver '{}' on hub port {}; using first", driverName, hubPort);
        }

        URL appiumUrl = matches.get(0).getServerUrl();
        if (UiAutomator2Provisioner.provision(appiumUrl)) {
            resp.setStatus(HttpServletResponse.SC_OK);
        } else {
            resp.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            resp.setContentType("text/plain");
            resp.getWriter().println("UiAutomator2 provisioning failed; see sidecar log for details");
        }
    }
}
