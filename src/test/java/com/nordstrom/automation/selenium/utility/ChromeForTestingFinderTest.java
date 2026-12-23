package com.nordstrom.automation.selenium.utility;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.junit.Test;

public class ChromeForTestingFinderTest {

    private static Path install(Path folder) throws IOException {
        Path binary = folder.resolve(ChromeForTestingFinder.BINARY_PATH);
        Files.createDirectories(binary.getParent());
        Files.createFile(binary);
        assertTrue(binary.toFile().setExecutable(true));
        return binary;
    }

    @Test
    public void testNotInstalled() throws IOException {
        Path folder = Files.createTempDirectory("apps");
        assertEquals(Optional.empty(), ChromeForTestingFinder.find(folder));
    }

    @Test
    public void testUserFolderTakesPrecedence() throws IOException {
        Path userApps = Files.createTempDirectory("user-apps");
        Path localApps = Files.createTempDirectory("local-apps");
        Path localBinary = install(localApps);
        assertEquals(Optional.of(localBinary.toString()), ChromeForTestingFinder.find(userApps, localApps));
        Path userBinary = install(userApps);
        assertEquals(Optional.of(userBinary.toString()), ChromeForTestingFinder.find(userApps, localApps));
    }

    @Test
    public void testOtherBrowsersAreIgnored() {
        assertEquals(Optional.empty(), ChromeForTestingFinder.find("firefox"));
        assertEquals(Optional.empty(), ChromeForTestingFinder.find("MicrosoftEdge"));
    }
}
