package com.nordstrom.automation.selenium.utility;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * This class finds the copy of <b>Google Chrome for Testing</b> that {@code ChromeDriver} launches by default on macOS.
 * <p>
 * On macOS, {@code ChromeDriver} prefers <b>Google Chrome for Testing</b> to <b>Google Chrome</b>, but neither
 * <b>WebDriverManager</b> nor <b>SeleniumManager</b> checks for this application. Without the path to this browser,
 * these managers can provide a driver that doesn't match the browser that gets launched.
 *
 * @since [next-major]
 */
final class ChromeForTestingFinder {

    static final String BINARY_PATH =
            "Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing";

    /**
     * Private constructor to prevent instantiation.
     */
    private ChromeForTestingFinder() {
        throw new AssertionError("ChromeForTestingFinder is a static utility class that cannot be instantiated");
    }

    /**
     * Find the installed copy of <b>Google Chrome for Testing</b>, if the specified browser is Chrome.
     * <p>
     * <b>NOTE</b>: The application folders are searched in the same order as {@code ChromeDriver}. These application
     * paths only exist on macOS, so nothing is found on other platforms.
     *
     * @param browserName browser name
     * @return (optional) path to the browser executable
     */
    static Optional<String> find(String browserName) {
        if (!"chrome".equals(browserName)) return Optional.empty();
        return find(Paths.get(System.getProperty("user.home"), "Applications"), Paths.get("/Applications"));
    }

    /**
     * Find <b>Google Chrome for Testing</b> in the specified application folders.
     *
     * @param folders application folders, in search order
     * @return (optional) path to the browser executable
     */
    static Optional<String> find(Path... folders) {
        return Stream.of(folders).map(folder -> folder.resolve(BINARY_PATH))
                .filter(Files::isExecutable).map(Path::toString).findFirst();
    }
}
