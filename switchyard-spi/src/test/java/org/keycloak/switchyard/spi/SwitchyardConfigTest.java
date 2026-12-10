// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.jboss.logmanager.formatters.PatternFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.switchyard.common.ClusterName;

class SwitchyardConfigTest {

    private static final PatternFormatter MESSAGE = new PatternFormatter("%s");

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[] {
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32 });

    private static final String SECRET = "a-shared-secret-of-at-least-32-bytes";

    private final List<String> lines = new ArrayList<>();
    private final Logger logger = Logger.getLogger(SwitchyardConfig.class.getName());
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            lines.add(record.getLevel().getName() + " " + MESSAGE.format(record));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void capture() {
        logger.addHandler(handler);
    }

    @AfterEach
    void release() {
        logger.removeHandler(handler);
    }

    private static Map<String, String> options(String... extra) {
        Map<String, String> options = new HashMap<>(Map.of("cluster", "blue", "proxy-url", "https://proxy:9000", "secret", SECRET, "encryption-key", KEY));
        for (int i = 0; i < extra.length; i += 2) {
            options.put(extra[i], extra[i + 1]);
        }
        return options;
    }

    @Test
    void secretShorterThan32BytesRefusesTheStart() {
        // 16 umlauts are 32 bytes in UTF-8, 15 and an ASCII letter are 31
        assertTrue(SwitchyardConfig.read(options("secret", "ä".repeat(16))::get).isPresent());
        var e = assertThrows(IllegalArgumentException.class, () -> SwitchyardConfig.read(options("secret", "ä".repeat(15) + "a")::get));
        assertEquals("--spi-events-listener--switchyard--secret must be at least 32 bytes in UTF-8", e.getMessage());
    }

    @Test
    void httpProxyUrlLogsWarning() {
        assertTrue(SwitchyardConfig.read(options("proxy-url", "http://proxy:9000")::get).isPresent());
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("WARN The option --spi-events-listener--switchyard--proxy-url uses http")), lines.toString());
        lines.clear();
        assertTrue(SwitchyardConfig.read(options()::get).isPresent());
        assertTrue(lines.stream().noneMatch(line -> line.contains("uses http")), lines.toString());
    }

    /** R-CFG-3: the extension appends the paths of its endpoints to the base URL, which has no path of its own. */
    @Test
    void proxyUrlIsTheBaseOfTheEndpoints() {
        assertEquals(URI.create("https://proxy:9000/q/switchyard/events"), SwitchyardConfig.read(options()::get).orElseThrow().eventsUrl());
        assertEquals(URI.create("https://proxy:9000/q/switchyard/events"),
                SwitchyardConfig.read(options("proxy-url", "https://proxy:9000/")::get).orElseThrow().eventsUrl());
        var e = assertThrows(IllegalArgumentException.class,
                () -> SwitchyardConfig.read(options("proxy-url", "https://proxy:9000/q/switchyard/events")::get));
        assertTrue(e.getMessage().startsWith("--spi-events-listener--switchyard--proxy-url must be the base URL"), e.getMessage());
    }

    /** R-CFG-10: an unknown or removed option logs a WARN with the closest option or its replacement, in both property forms. */
    @Test
    void unknownOptionsAreNamed() {
        List<String> warnings = SwitchyardConfig.unknownOptions(Set.of(
                "kc.spi-events-listener--switchyard--secret",
                "kc.spi-events-listener--switchyard--dispatch-timout",
                "kc.spi-events-listener-switchyard-ingestion-url",
                "kc.spi-events-listener--switchyard--default-capture-state",
                "kc.spi-events-listener--switchyard--peer-url",
                "kc.spi-events-listener--switchyard--direct-apply-window",
                "kc.spi-events-listener-switchyard-cluster",
                "kc.spi-events-listener--other--secret"));
        assertEquals(List.of(
                "The option --spi-events-listener--switchyard--default-capture-state was removed and Switchyard ignores it; "
                        + "a new installation sleeps, and the proxy sets the capture state",
                "Switchyard ignores the unknown option --spi-events-listener--switchyard--dispatch-timout; "
                        + "did you mean --spi-events-listener--switchyard--dispatch-timeout?",
                "The option --spi-events-listener--switchyard--ingestion-url was removed and Switchyard ignores it; "
                        + "use --spi-events-listener--switchyard--proxy-url with the base URL of the proxy's management interface, such as https://proxy:9000"),
                warnings);
    }

    @Test
    void missingOptionDisablesSwitchyard() {
        assertTrue(SwitchyardConfig.read(options("secret", " ")::get).isEmpty());
    }

    @Test
    void completeOptionsWithDefaultTimeout() {
        SwitchyardConfig config = SwitchyardConfig.read(options("cluster", "green")::get).orElseThrow();
        assertEquals(ClusterName.GREEN, config.cluster());
        assertEquals(Duration.ofMillis(300), config.dispatchTimeout());
        assertEquals(100, config.resyncMaxEntries());
        assertEquals(Duration.ofSeconds(5), config.outboxSendTimeout());
        assertEquals(Duration.ofHours(1), config.outboxMaxRetryTime());
        assertNull(config.peerUrl());
        assertEquals(Duration.ofSeconds(5), config.directApplyWindow());
        assertEquals(ItemCipher.keyId(config.encryptionKey()), new ItemCipher(config.encryptionKey()).keyId());
        assertFalse(config.toString().contains(KEY), "the key is not in the configuration's text");
        assertTrue(lines.isEmpty(), "no log line: " + lines);
    }

    @Test
    void outboxOptionsTakeMinutesAndHoursAndArePositive() {
        SwitchyardConfig config = SwitchyardConfig.read(options("outbox-send-timeout", "2s", "outbox-max-retry-time", "90m")::get).orElseThrow();
        assertEquals(Duration.ofSeconds(2), config.outboxSendTimeout());
        assertEquals(Duration.ofMinutes(90), config.outboxMaxRetryTime());
        assertEquals(Duration.ofHours(2), SwitchyardConfig.read(options("outbox-max-retry-time", "2h")::get).orElseThrow().outboxMaxRetryTime());
        assertThrows(IllegalArgumentException.class, () -> SwitchyardConfig.read(options("outbox-send-timeout", "0s")::get));
    }

    @Test
    void peerUrlIsAnOptionalBaseAndDirectApplyWindowIsPositive() {
        SwitchyardConfig config = SwitchyardConfig.read(options("peer-url", "https://keycloak-green:8443", "direct-apply-window", "2s")::get).orElseThrow();

        assertEquals(URI.create("https://keycloak-green:8443"), config.peerUrl());
        assertEquals(Duration.ofSeconds(2), config.directApplyWindow());
        assertEquals(Duration.ofSeconds(5), SwitchyardConfig.read(options("peer-url", "https://keycloak-green:8443")::get).orElseThrow().directApplyWindow());
        assertThrows(IllegalArgumentException.class, () -> SwitchyardConfig.read(options("peer-url", "https://keycloak-green:8443/realms/master")::get));
        assertThrows(IllegalArgumentException.class, () -> SwitchyardConfig.read(options("peer-url", "ftp://keycloak-green:21")::get));
        assertThrows(IllegalArgumentException.class, () -> SwitchyardConfig.read(options("direct-apply-window", "0s")::get));
    }

    @Test
    void resyncMaxEntriesIsConfigurableAndPositive() {
        assertEquals(5, SwitchyardConfig.read(options("resync-max-entries", "5")::get).orElseThrow().resyncMaxEntries());
        assertThrows(IllegalArgumentException.class, () -> SwitchyardConfig.read(options("resync-max-entries", "0")::get));
    }

    /** R-CFG-8: a missing, malformed or short key leaves Switchyard unconfigured with one ERROR line that names the option and not the value. */
    @ParameterizedTest
    @ValueSource(strings = { "", "not base64!", "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHw==" })
    void missingMalformedOrShortKeyDisablesSwitchyard(String key) {
        assertTrue(SwitchyardConfig.read(options("encryption-key", key)::get).isEmpty());
        assertEquals(1, lines.size(), "one line: " + lines);
        String line = lines.getFirst();
        assertTrue(line.startsWith("ERROR ") && line.contains("--spi-events-listener--switchyard--encryption-key"), line);
        assertTrue(key.isEmpty() || !line.contains(key), "the line does not contain the value: " + line);
    }
}
