package net.transferproxy.ispsender;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Runs panel-test.cjs, which drives the panel's own script. Skipped where Node.js is missing. */
class PanelScriptTest {
    @Test
    void formsSendOnlyTheirChangesAndNoticeAnOutdatedPage() throws Exception {
        assumeTrue(hasNode(), "Node.js is not installed");
        Process process =
                new ProcessBuilder("node", file("/web/panel-test.cjs"), file("/web/app.js"))
                        .redirectErrorStream(true)
                        .start();
        String output =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
    }

    private static boolean hasNode() throws InterruptedException {
        try {
            return new ProcessBuilder("node", "--version").start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static String file(String resource) throws Exception {
        return Path.of(PanelScriptTest.class.getResource(resource).toURI()).toString();
    }
}
