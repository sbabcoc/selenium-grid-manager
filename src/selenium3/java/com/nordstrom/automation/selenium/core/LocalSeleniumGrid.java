package com.nordstrom.automation.selenium.core;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import org.openqa.selenium.net.PortProber;

import com.nordstrom.automation.selenium.AbstractSeleniumConfig.SeleniumSettings;
import com.nordstrom.automation.selenium.DriverPlugin;
import com.nordstrom.automation.selenium.ManagedDriverPlugin;
import com.nordstrom.automation.selenium.SeleniumConfig;
import com.nordstrom.automation.selenium.plugins.UiAutomator2Plugin;
import com.nordstrom.automation.selenium.core.registration.LifecycleRegistrationStrategy;
import com.nordstrom.automation.selenium.core.registration.RegistrationStrategy;
import com.nordstrom.automation.selenium.sidecar.GridHubPortAllocator;
import com.nordstrom.automation.selenium.sidecar.SidecarClient;
import com.nordstrom.automation.selenium.sidecar.SidecarManager;
import com.nordstrom.automation.selenium.utility.HostUtils;
import com.nordstrom.common.file.PathUtils;
import com.nordstrom.common.jar.JarUtils;

/**
 * This class launches Selenium Grid server instances, each in its own system process. Clients of this class specify
 * the role of the server (either {@code hub} or {@code node}), and they get a {@link Process} object for managing
 * the server lifetime as a result.
 * <p>
 * The output of the process is redirected to a file named <u>grid-<i>&lt;role&gt;</i>.log</u> in the test context
 * output directory. Process error output is redirected, so this log file will contain both standard output and errors.
 * <p>
 * <b>NOTE</b>: If no test context is specified, the log file will be stored in the "current" directory of the parent
 * Java process.  
 */
public class LocalSeleniumGrid extends SeleniumGrid {

    private static final String OPT_ROLE = "-role";
    private static final String OPT_HOST = "-host";
    private static final String OPT_PORT = "-port";

    private static final String[] DEPENDENCY_CONTEXTS = {
        // --- core framework dependencies (version-agnostic) ---
        "org.apache.commons.configuration2.ex.ConfigurationException",
        "com.nordstrom.automation.selenium.exceptions.SeleniumFoundationException",
        "com.nordstrom.automation.settings.SettingsCore",
        "org.apache.commons.logging.Log",
        "org.apache.commons.text.lookup.StringLookupFactory",
        "org.apache.commons.beanutils.BeanIntrospector",
        "org.apache.http.client.methods.HttpUriRequest",
        "org.apache.http.HttpRequest",

        // --- dependencies common to both S3 and S4 (see S4 LocalSeleniumGrid for counterpart) ---
        "com.nordstrom.common.file.PathUtils",             // java-utils
        "org.apache.commons.lang3.reflect.FieldUtils",     // commons-lang3
        "com.beust.jcommander.JCommander",                 // jcommander
        "com.google.common.collect.ImmutableMap",          // guava
        "org.openqa.selenium.BuildInfo",                   // selenium-api
        "javax.servlet.Servlet",                           // servlet-api
        "org.openqa.selenium.json.Json",                   // selenium-remote-driver (S3) / selenium-json (S4)

        // --- Selenium 3 launcher-specific dependencies ---
        "com.nordstrom.automation.selenium.core.LocalSeleniumGrid",
        "net.bytebuddy.matcher.ElementMatcher",
        "org.seleniumhq.jetty9.util.thread.ThreadPool",
        "okhttp3.ConnectionPool",
        "okio.BufferedSource",
        "ch.qos.logback.classic.spi.ThrowableProxy",
        "kotlin.jvm.internal.Intrinsics",
        "org.apache.commons.exec.Executor",
        "io.github.bonigarcia.wdm.WebDriverManager",
        "org.apache.hc.core5.http.ClassicHttpRequest",
        "org.apache.hc.client5.http.ssl.TlsSocketStrategy",
        "org.brotli.dec.BrotliInputStream",
        "org.apache.commons.compress.archivers.tar.TarArchiveInputStream",
        "org.apache.commons.io.input.NullInputStream",
        "org.apache.hc.core5.http2.HttpVersionPolicy",
        "com.google.gson.JsonSyntaxException"
    };

    /**
     * Constructor for Selenium Grid from server objects.
     * <p>
     * This is used to create an interface for a newly-created local Grid.<br>
     * <b>NOTE</b>: The represented local Grid instance is <b>NOT</b> immediately activated. Activation is performed
     * by {@link GridUtility#getDriver()} the first time a supported driver is requested.
     *
     * @param config {@link SeleniumConfig} object
     * @param hubServer {@link GridServer} object for hub host
     * @param nodeServers array of {@link GridServer} objects for node hosts
     * @throws IOException if unable to acquire Grid details
     */
    public LocalSeleniumGrid(SeleniumConfig config, GridServer hubServer, GridServer... nodeServers)
            throws IOException {
        
        this.hubServer = Objects.requireNonNull(hubServer, "[hubServer] must be non-null");
        if (nodeServers.length > 0) {
            LOGGER.debug("Assembling graph of pending grid at: {}", hubServer.getUrl());
            for (GridServer nodeServer : nodeServers) {
                String nodeEndpoint = nodeServer.getUrl().getProtocol() + "://" + nodeServer.getUrl().getAuthority();
                URL nodeUrl = URI.create(nodeEndpoint).toURL();
                this.nodeServers.put(nodeUrl, nodeServer);
                this.personalities.putAll(nodeServer.getPersonalities());
            }
            LOGGER.debug("{}: Personalities => {}", hubServer.getUrl(), personalities.keySet());
        } else {
            LOGGER.debug("Queued up servlet container at: {}", hubServer.getUrl());
        }
    }
    
    /**
     * {@inheritDoc}
     */
    @Override
    public void activate() throws IOException, InterruptedException, TimeoutException {
        startGrid(getHubServer(), getNodeServers().values());
    }

    /**
     * {@inheritDoc}
     * <p>
     * Extends the base implementation to also verify that all node servers
     * in this collection are active.
     */
    @Override
    public boolean isActive() {
        if (!super.isActive()) return false;
        for (GridServer nodeServer : getNodeServers().values()) {
            if (!nodeServer.isActive()) return false;
        }
        return true;
    }
    
    /**
     * Start the hub server (if not already active), prime PM2 if needed, then
     * start every node server and wait for the grid to become ready.
     *
     * @param hubServer hub server for this Grid collection
     * @param nodeServers node servers for this Grid collection
     * @throws IOException if an I/O error occurs
     * @throws InterruptedException if this thread was interrupted
     * @throws TimeoutException if host timeout interval exceeded
     */
    private static void startGrid(GridServer hubServer, Collection<GridServer> nodeServers)
            throws IOException, InterruptedException, TimeoutException {
        hubServer.start();
        
        boolean hasActiveAppium = nodeServers.stream()
                .anyMatch(ns -> ns instanceof AppiumGridServer && ns.isActive());
        boolean hasInactiveAppium = nodeServers.stream()
                .anyMatch(ns -> ns instanceof AppiumGridServer && !ns.isActive());
        
        if (hasInactiveAppium && !hasActiveAppium) {
            LocalGridUtility.primePm2Daemon();
        }
        
        for (GridServer nodeServer : nodeServers) {
            nodeServer.start();
        }
        
        awaitGridReady(hubServer, nodeServers);
        
        // provision devices for newly-started UiAutomator2 Appium servers
        for (GridServer nodeServer : nodeServers) {
            if (nodeServer instanceof AppiumGridServer && UiAutomator2Plugin.DRIVER_NAME
                    .equalsIgnoreCase(((AppiumGridServer) nodeServer).getBrowserName())) {
                UiAutomator2Provisioner.provision(nodeServer.getUrl());
            }
        }
    }
    
    /**
     * Wait until the indicated Grid collection is entirely ready.
     * 
     * @param hubServer Grid hub server
     * @param nodeServers collection of Grid node servers
     * @throws InterruptedException if this thread was interrupted
     * @throws TimeoutException if host timeout interval exceeded
     */
    public static void awaitGridReady(GridServer hubServer, Collection<GridServer> nodeServers)
            throws TimeoutException, InterruptedException {
        
        SeleniumConfig config = SeleniumConfig.getConfig();
        long maxWait = config.getLong(SeleniumSettings.HOST_TIMEOUT.key()) * 1000;
        long maxTime = System.currentTimeMillis() + maxWait;
        while (!isGridReady(config, hubServer, nodeServers)) {
            if ((maxWait > 0) && (System.currentTimeMillis() > maxTime)) {
                throw new TimeoutException("Timed out waiting for Grid collection to be ready");
            }
            Thread.sleep(100);
        }
    }
    
    /**
     * Determine if the indicated Grid collection is entirely ready.
     * 
     * @param config {@link SeleniumConfig} object
     * @param hubServer Grid hub server
     * @param nodeServers collection of Grid node servers
     * @return {@code true} if the entire Grid collection is ready; otherwise {@code false}
     */
    static boolean isGridReady(SeleniumConfig config, GridServer hubServer, Collection<GridServer> nodeServers) {
        if (!GridServer.isHubActive(hubServer.getUrl())) return false;
        for (GridServer nodeServer : nodeServers) {
            if (!GridServer.isNodeRegistered(hubServer.getUrl(), nodeServer.getUrl())) {
                // Appium 4 no longer self-registers with Selenium 3 hubs ('--nodeconfig' was removed);
                // register PM2-managed Appium servers on their behalf once they're ready
                if (nodeServer instanceof AppiumGridServer) {
                    AppiumNodeRegistrar.registerIfReady(hubServer.getUrl(), (AppiumGridServer) nodeServer);
                }
                return false;
            }
        }
        return true;
    }
    
    /**
     * Create an object that represents the local Selenium Grid instance.
     * <p>
     * <b>NOTE</b>: This method does <b>NOT</b> activate the represented local Grid instance.
     * <b>NOTE</b>: This method stores the hub host URL in the {@link SeleniumSettings#HUB_HOST HUB_HOST} property for
     * subsequent retrieval.
     * 
     * @param config {@link SeleniumConfig} object
     * @param hubUrl {@link URL} for grid hub host (may be {@code null})
     * @return {@link SeleniumGrid} object for local Grid
     * @throws IOException if an I/O error occurs
     * @throws ServiceConfigurationError if unable to instantiate all configured driver plugins
     */
    public static SeleniumGrid create(SeleniumConfig config, final URL hubUrl) throws IOException {
        Objects.requireNonNull(config, "[config] must be non-null");
        SidecarManager.ensureRunning();

        GridServer hubServer = null;
        SeleniumGrid seleniumGrid = null;

        String launcherClassName = config.getString(SeleniumSettings.GRID_LAUNCHER.key());
        String[] dependencyContexts = getDependencyContexts(config);
        String workingDir = config.getString(SeleniumSettings.GRID_WORKING_DIR.key());
        Path workingPath = (workingDir == null || workingDir.isEmpty()) ? null : Paths.get(workingDir);

        Path hubConfigPath = GridConfigFactoryImpl.INSTANCE.createHubConfig(config);
        String hostUrl = HostUtils.getLocalHost();

        // resolve hub URL from parameter, configured port, or null
        Integer configuredHubPort = config.getInteger(SeleniumSettings.HUB_PORT.key(), null);
        URL resolvedHubUrl = (hubUrl != null) ? hubUrl
                : (configuredHubPort != null) ? LocalGridServer.getServerUrl(hostUrl, configuredHubPort)
                : null;

        // if a hub URL is resolvable and already active — reconnect
        if (resolvedHubUrl != null && GridServer.isHubActive(resolvedHubUrl)) {
            // verify API version matches current runtime
            LocalGridUtility.verifyHubVersion(resolvedHubUrl);
            boolean managed = SidecarClient.isManaged(resolvedHubUrl);
            if (config.getBoolean(SeleniumSettings.MONITOR_UNMANAGED_HUBS.key()) && !managed) {
                int apiVersion = GridUtility.probeApiVersion(resolvedHubUrl);
                if (apiVersion > 0) {
                    SidecarManager.ensureRunning();
                    SidecarClient.monitor(resolvedHubUrl, apiVersion);
                }
            }
            seleniumGrid = new SeleniumGrid(resolvedHubUrl);
            hubServer = seleniumGrid.getHubServer();
        // if hub URL or port was specified — launch at that port
        } else if (resolvedHubUrl != null) {
            int hubPort = resolvedHubUrl.getPort();
            hubServer = create(config, launcherClassName, dependencyContexts, true, hubPort, hubPort,
                    new LifecycleRegistrationStrategy(), hubConfigPath, workingPath,
                    LocalGridUtility.getOutputPath(config, true), null);
        } else {
            // nothing configured — allocate hub port
            int hubPort = GridHubPortAllocator.allocateHub();
            hubServer = create(config, launcherClassName, dependencyContexts, true, hubPort, hubPort,
                    new LifecycleRegistrationStrategy(), hubConfigPath, workingPath,
                    LocalGridUtility.getOutputPath(config, true), null);
        }

        // store hub host and hub port in system properties for subsequent retrieval
        System.setProperty(SeleniumSettings.HUB_HOST.key(), hubServer.getUrl().toString());
        System.setProperty(SeleniumSettings.HUB_PORT.key(), Integer.toString(hubServer.getUrl().getPort()));

        List<GridServer> nodeServers = new ArrayList<>();
        
        // iterate over configured driver plugins
        for (ManagedDriverPlugin driverPlugin : LocalGridUtility.getLocalDriverPlugins(config)) {
            // if creating new local Grid or active Grid doesn't include current driver plug-in
            if (seleniumGrid == null || !seleniumGrid.personalities.containsKey(driverPlugin.getBrowserName())) {
                // add server for this driver plug-in to nodes list
                nodeServers.add(driverPlugin.create(config, launcherClassName, dependencyContexts,
                        hubServer.getUrl(), workingPath));
            }
        }
        
        // if graphing active Grid
        if (seleniumGrid != null) {
            // if no local nodes added
            if (nodeServers.isEmpty()) {
                return seleniumGrid;
            // otherwise (local nodes added)
            } else {
                try {
                    startGrid(hubServer, nodeServers);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted activating new local nodes", e);
                } catch (IOException | TimeoutException e) {
                    throw new IllegalStateException("Failed activating new local nodes", e);
                }
            }
            
            return new SeleniumGrid(hubUrl);
        } else {
            return new LocalSeleniumGrid(config, hubServer, nodeServers.toArray(new GridServer[0]));
        }
    }

    /**
     * Create an object that represents a Selenium Grid server with the specified arguments.
     * <p>
     * <b>NOTE</b>: The created object defines a separate process for managing the local server, but does <b>NOT</b>
     * start this process.
     * 
     * @param config {@link SeleniumConfig} object
     * @param launcherClassName fully-qualified name of {@code GridLauncher} class
     * @param dependencyContexts fully-qualified names of context classes for Selenium Grid dependencies
     * @param isHub role of Grid server being started ({@code true} = hub; {@code false} = node)
     * @param port port that Grid server should use; -1 to specify auto-configuration
     * @param hubPort port of the hub for the Grid collection this server belongs to
     * @param registrationStrategy {@link RegistrationStrategy} for registering
     *        this server with the sidecar
     * @param configPath {@link Path} to server configuration file
     * @param workingPath {@link Path} of working directory for server process; {@code null} for default
     * @param outputPath {@link Path} to output log file; {@code null} to decline log-to-file
     * @param driverPlugin {@link DriverPlugin} whose personalities and browser name this server
     *        should expose; {@code null} for hub servers, which have no associated driver
     * @param propertyNames optional array of property names to propagate to server process
     * @return {@link LocalGridServer} object for managing the server process
     */
    public static LocalGridServer create(final SeleniumConfig config,
            final String launcherClassName, final String[] dependencyContexts,
            final boolean isHub, final Integer port, final int hubPort,
            final RegistrationStrategy registrationStrategy,
            final Path configPath, final Path workingPath, final Path outputPath,
            final DriverPlugin driverPlugin, final String... propertyNames) {

        List<String> argsList = new ArrayList<>();
        
        String gridRole = isHub ? "hub" : "node";
        boolean doDebug = isHub ?
                config.getBoolean(SeleniumSettings.HUB_DEBUG.key()) :
                config.getBoolean(SeleniumSettings.NODE_DEBUG.key());
        String address = doDebug ? (isHub ? "8000" : "8001") : null;
        
        // specify server role
        argsList.add(OPT_ROLE);
        argsList.add(gridRole);
        
        String hostUrl = HostUtils.getLocalHost();
        
        // specify server host
        argsList.add(OPT_HOST);
        argsList.add(hostUrl);
        
        Integer portNum = (port == -1) ? PortProber.findFreePort(): port;
        
        // specify server port
        argsList.add(OPT_PORT);
        argsList.add(portNum.toString());
        
        // specify server configuration file
        argsList.add("-" + gridRole + "Config");
        argsList.add(configPath.toString());
        
        // specify Grid launcher class name
        argsList.add(0, launcherClassName);
        
        // propagate Java System properties
        for (String name : propertyNames) {
            String value = System.getProperty(name);
            if (value != null) {
                argsList.add(0, "-D" + name + "=" + value);
            }
        }
        
        // get dependency context paths
        List<String> contextPaths = JarUtils.getContextPaths(dependencyContexts);
        // extract classpath specification
        String classPath = contextPaths.remove(0);
        // for each specified Java agent...
        for (String agentSpec : contextPaths) {
            // ... specify a 'javaagent' argument
            argsList.add(0, agentSpec);
        }
        
        // specify Java class path
        argsList.add(0, classPath);
        argsList.add(0, "-cp");
        
        // if debugging spec'd
        if (address != null) {
            // add JDWP library: suspend grid server on launch, listen on 8000 (hub) or 8001 (node)
            argsList.add(0, "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=" + address);
        }
        
        argsList.add(0, System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        ProcessBuilder builder = new ProcessBuilder(argsList);
        builder.environment().put("PATH", PathUtils.getSystemPath());
        return new LocalGridServer(hostUrl, portNum, isHub, hubPort,
                builder, workingPath, outputPath, registrationStrategy, driverPlugin);
    }

    /**
     * Get dependency contexts for the configured Grid launcher and <b>Selenium
     * Foundation</b>'s own core framework, combined with any additions/removals
     * specified via {@link SeleniumSettings#DEP_CONTEXTS_INSERT} and
     * {@link SeleniumSettings#DEP_CONTEXTS_DELETE}.
     *
     * @param config {@link SeleniumConfig} object
     * @return array of dependency context class names
     *
     * @since 36.2.0
     */
    public static String[] getDependencyContexts(SeleniumConfig config) {
        String gridLauncher = config.getString(SeleniumSettings.GRID_LAUNCHER.key());
        if (gridLauncher == null) {
            throw new IllegalStateException("No Grid launcher setting was specified — set "
                    + SeleniumSettings.GRID_LAUNCHER.key());
        }

        Set<String> contexts = new LinkedHashSet<>();
        contexts.add(gridLauncher);

        String slotMatcher = config.getString(SeleniumSettings.SLOT_MATCHER.key());
        if (slotMatcher != null) contexts.add(slotMatcher);

        contexts.addAll(Arrays.asList(DEPENDENCY_CONTEXTS));

        String contextsToDelete = config.getString(SeleniumSettings.DEP_CONTEXTS_DELETE.key());
        if (contextsToDelete != null && !contextsToDelete.trim().isEmpty()) {
            contexts.removeAll(Arrays.asList(contextsToDelete.trim().split("\\s*,\\s*")));
        }
        String contextsToInsert = config.getString(SeleniumSettings.DEP_CONTEXTS_INSERT.key());
        if (contextsToInsert != null && !contextsToInsert.trim().isEmpty()) {
            contexts.addAll(Arrays.asList(contextsToInsert.trim().split("\\s*,\\s*")));
        }
        return contexts.toArray(new String[0]);
    }
}
