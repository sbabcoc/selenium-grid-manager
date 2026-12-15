package com.nordstrom.automation.selenium.plugins;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import com.nordstrom.automation.selenium.SeleniumConfig;

/**
 * This class is the plug-in for the <b>Windows</b> engine of <b>Appium</b>
 * <p>
 * <b>NOTE</b>: This plug-in uses the <b>Wincore</b> driver ({@code appium-wincore-driver}), the successor of
 * the retired <b>Windows</b> driver. The browser name and personality remain <b>Windows</b>.
 */
public class WindowsPlugin extends AbstractAppiumPlugin {

    /** driver name */
    public static final String DRIVER_NAME = "Windows";
    
    /** Appium automation name */
    public static final String AUTOMATION_NAME = "Wincore";
    
    /**
     * Constructor for <b>WindowsPlugin</b> objects.
     */
    public WindowsPlugin() {
        super(DRIVER_NAME);
    }

    private static final String CAPABILITIES =
            "{\"appium:automationName\":\"Wincore\",\"platformName\":\"Windows\"}";
    
    private static final String BASELINE =
            "{\"appium:automationName\":\"Wincore\",\"platformName\":\"Windows\"," +
             "\"nord:options\":{\"personality\":\"Windows\"," +
                               "\"pluginClass\":\"com.nordstrom.automation.selenium.plugins.WindowsPlugin\"}}";
    
    private static final Map<String, String> PERSONALITIES;
    
    /** Appium Java client 11+ (Selenium 4) */
    private static final String WINCORE_DRIVER_CLASS_NAME = "io.appium.java_client.wincore.WincoreDriver";
    
    /** Appium Java client 7.x (Selenium 3): sets only 'platformName', so it can drive a Wincore session */
    private static final String WINDOWS_DRIVER_CLASS_NAME = "io.appium.java_client.windows.WindowsDriver";
    
    static {
        Map<String, String> personalities = new HashMap<>();
        personalities.put(DRIVER_NAME, BASELINE);
        PERSONALITIES = Collections.unmodifiableMap(personalities);
    }
    
    /**
     * {@inheritDoc}
     */
    @Override
    public String getCapabilities(SeleniumConfig config) {
        return CAPABILITIES;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Map<String, String> getPersonalities() {
        return PERSONALITIES;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String getAutomationName() {
        return AUTOMATION_NAME;
    }

    /**
     * {@inheritDoc}
     * <p>
     * <b>NOTE</b>: Returns {@code WincoreDriver} if the Appium Java client provides it; otherwise
     * {@code WindowsDriver}.
     */
    @Override
    public String getDriverClassName() {
        try {
            Class.forName(WINCORE_DRIVER_CLASS_NAME, false, WindowsPlugin.class.getClassLoader());
            return WINCORE_DRIVER_CLASS_NAME;
        } catch (ClassNotFoundException e) {
            return WINDOWS_DRIVER_CLASS_NAME;
        }
    }

}
