// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import javax.crypto.SecretKey;

import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The SPI options {@code --spi-events-listener--switchyard--*} (R-CFG-3).
 */
public record SwitchyardConfig(ClusterName cluster, URI proxyUrl, String secret, Duration dispatchTimeout, int resyncMaxEntries,
        Duration captureRefreshInterval, SecretKey encryptionKey, Duration outboxSendTimeout, Duration outboxMaxRetryTime, URI peerUrl,
        Duration directApplyWindow) {

    public static final Duration DEFAULT_DISPATCH_TIMEOUT = Duration.ofMillis(300);
    public static final int DEFAULT_RESYNC_MAX_ENTRIES = 100;
    public static final Duration DEFAULT_CAPTURE_REFRESH_INTERVAL = Duration.ofSeconds(60);
    public static final Duration DEFAULT_OUTBOX_SEND_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_OUTBOX_MAX_RETRY_TIME = Duration.ofHours(1);
    public static final Duration DEFAULT_DIRECT_APPLY_WINDOW = Duration.ofSeconds(5);
    static final String OPTION_PREFIX = "--spi-events-listener--switchyard--";
    /** The shortest shared secret, in UTF-8 bytes (R-CFG-11). */
    static final int MIN_SECRET_BYTES = 32;
    private static final String OPT_CLUSTER = "cluster";
    private static final String OPT_PROXY_URL = "proxy-url";
    private static final String OPT_SECRET = "secret";
    private static final String OPT_ENCRYPTION_KEY = "encryption-key";
    private static final String OPT_DISPATCH_TIMEOUT = "dispatch-timeout";
    private static final String OPT_RESYNC_MAX_ENTRIES = "resync-max-entries";
    private static final String OPT_CAPTURE_REFRESH_INTERVAL = "capture-refresh-interval";
    private static final String OPT_OUTBOX_SEND_TIMEOUT = "outbox-send-timeout";
    private static final String OPT_OUTBOX_MAX_RETRY_TIME = "outbox-max-retry-time";
    private static final String OPT_PEER_URL = "peer-url";
    private static final String OPT_DIRECT_APPLY_WINDOW = "direct-apply-window";
    /** The option names without the prefix, as the reference page lists them. */
    static final List<String> OPTIONS = List.of(OPT_CLUSTER, OPT_PROXY_URL, OPT_SECRET, OPT_ENCRYPTION_KEY, OPT_DISPATCH_TIMEOUT, OPT_RESYNC_MAX_ENTRIES, OPT_CAPTURE_REFRESH_INTERVAL,
            OPT_OUTBOX_SEND_TIMEOUT, OPT_OUTBOX_MAX_RETRY_TIME, OPT_PEER_URL, OPT_DIRECT_APPLY_WINDOW);
    /** Options that a release removed, with what replaces them (R-CFG-10). */
    static final Map<String, String> REMOVED = Map.of(
            "ingestion-url", "use " + OPTION_PREFIX + OPT_PROXY_URL + " with the base URL of the proxy's management interface, such as https://proxy:9000",
            "default-capture-state", "a new installation sleeps, and the proxy sets the capture state");
    private static final String PROPERTY_PREFIX = "kc.spi-events-listener--switchyard--";
    private static final String LEGACY_PROPERTY_PREFIX = "kc.spi-events-listener-switchyard-";
    /** The path of the proxy's ingestion endpoint, below {@code proxy-url}. */
    static final String EVENTS_PATH = "/q/switchyard/events";

    private static final Logger LOG = Logger.getLogger(SwitchyardConfig.class);

    public SwitchyardConfig(ClusterName cluster, URI proxyUrl, String secret, Duration dispatchTimeout, int resyncMaxEntries,
            Duration captureRefreshInterval, SecretKey encryptionKey, Duration outboxSendTimeout, Duration outboxMaxRetryTime) {
        this(cluster, proxyUrl, secret, dispatchTimeout, resyncMaxEntries, captureRefreshInterval, encryptionKey, outboxSendTimeout,
                outboxMaxRetryTime, null, DEFAULT_DIRECT_APPLY_WINDOW);
    }

    public static Optional<SwitchyardConfig> read(Config.Scope scope) {
        Set<String> names = new HashSet<>(scope.getPropertyNames());
        // the legacy form with single dashes, which Config.Scope.get still reads, appears only under the root scope
        scope.root().getPropertyNames().stream().filter(name -> name.startsWith(LEGACY_PROPERTY_PREFIX)).forEach(names::add);
        unknownOptions(names).forEach(LOG::warn);
        return read(scope::get);
    }

    /** The warnings for Keycloak property names of this provider that name no option (R-CFG-10). */
    static List<String> unknownOptions(Set<String> propertyNames) {
        List<String> warnings = new ArrayList<>();
        propertyNames.stream().sorted().forEach(property -> {
            String name = property.startsWith(PROPERTY_PREFIX) ? property.substring(PROPERTY_PREFIX.length())
                    : property.startsWith(LEGACY_PROPERTY_PREFIX) ? property.substring(LEGACY_PROPERTY_PREFIX.length()) : null;
            if (name == null || OPTIONS.contains(name)) {
                return;
            }
            if (REMOVED.containsKey(name)) {
                warnings.add("The option " + OPTION_PREFIX + name + " was removed and Switchyard ignores it; " + REMOVED.get(name));
            } else {
                warnings.add("Switchyard ignores the unknown option " + OPTION_PREFIX + name + "; did you mean " + OPTION_PREFIX + closest(name) + "?");
            }
        });
        return warnings;
    }

    private static String closest(String name) {
        return OPTIONS.stream().min(Comparator.comparingInt(option -> distance(name, option))).orElseThrow();
    }

    /** The Levenshtein distance. */
    private static int distance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int substitution = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j], current[j - 1]) + 1);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }

    /** The proxy's ingestion endpoint. */
    public URI eventsUrl() {
        return URI.create(proxyUrl.toString().replaceAll("/+$", "") + EVENTS_PATH);
    }

    /**
     * Returns the configuration, or empty after logging one {@code WARN} if a required option is missing (R-SPI-16),
     * or one {@code ERROR} if the encryption key is missing or is not a base64-encoded 256-bit key (R-CFG-8).
     */
    static Optional<SwitchyardConfig> read(UnaryOperator<String> options) {
        String cluster = blankToNull(options.apply(OPT_CLUSTER));
        String proxyUrl = blankToNull(options.apply(OPT_PROXY_URL));
        String secret = blankToNull(options.apply(OPT_SECRET));
        List<String> missing = new ArrayList<>();
        if (cluster == null) {
            missing.add(OPTION_PREFIX + OPT_CLUSTER);
        }
        if (proxyUrl == null) {
            missing.add(OPTION_PREFIX + OPT_PROXY_URL);
        }
        if (secret == null) {
            missing.add(OPTION_PREFIX + OPT_SECRET);
        }
        SecretKey encryptionKey = encryptionKey(options.apply(OPT_ENCRYPTION_KEY));
        if (!missing.isEmpty()) {
            LOG.warnf("Switchyard is not configured, so it captures nothing and rejects every apply request. Missing options: %s",
                    String.join(", ", missing));
            return Optional.empty();
        }
        if (encryptionKey == null) {
            return Optional.empty();
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException(OPTION_PREFIX + OPT_SECRET + " must be at least " + MIN_SECRET_BYTES + " bytes in UTF-8");
        }
        URI proxy = URI.create(proxyUrl);
        if (proxy.getHost() == null || (proxy.getPath() != null && !proxy.getPath().matches("/*")) || proxy.getQuery() != null) {
            throw new IllegalArgumentException(OPTION_PREFIX + OPT_PROXY_URL
                    + " must be the base URL of the proxy's management interface without a path, such as https://proxy:9000: " + proxyUrl);
        }
        if ("http".equalsIgnoreCase(proxy.getScheme())) {
            LOG.warnf("The option %s uses http, so the shared secret crosses the network in clear text; use https outside a test environment",
                    OPTION_PREFIX + OPT_PROXY_URL);
        }
        String timeout = blankToNull(options.apply(OPT_DISPATCH_TIMEOUT));
        String maxEntries = blankToNull(options.apply(OPT_RESYNC_MAX_ENTRIES));
        String refresh = blankToNull(options.apply(OPT_CAPTURE_REFRESH_INTERVAL));
        String sendTimeout = blankToNull(options.apply(OPT_OUTBOX_SEND_TIMEOUT));
        String maxRetryTime = blankToNull(options.apply(OPT_OUTBOX_MAX_RETRY_TIME));
        String peer = blankToNull(options.apply(OPT_PEER_URL));
        String applyWindow = blankToNull(options.apply(OPT_DIRECT_APPLY_WINDOW));
        return Optional.of(new SwitchyardConfig(ClusterName.valueOf(cluster.toUpperCase(Locale.ROOT)), proxy, secret,
                timeout == null ? DEFAULT_DISPATCH_TIMEOUT : parseDuration(timeout),
                maxEntries == null ? DEFAULT_RESYNC_MAX_ENTRIES : positive(OPT_RESYNC_MAX_ENTRIES, maxEntries),
                refresh == null ? DEFAULT_CAPTURE_REFRESH_INTERVAL : positive(OPT_CAPTURE_REFRESH_INTERVAL, parseDuration(refresh)), encryptionKey,
                sendTimeout == null ? DEFAULT_OUTBOX_SEND_TIMEOUT : positive(OPT_OUTBOX_SEND_TIMEOUT, parseDuration(sendTimeout)),
                maxRetryTime == null ? DEFAULT_OUTBOX_MAX_RETRY_TIME : positive(OPT_OUTBOX_MAX_RETRY_TIME, parseDuration(maxRetryTime)),
                peer == null ? null : peerUrl(peer),
                applyWindow == null ? DEFAULT_DIRECT_APPLY_WINDOW : positive(OPT_DIRECT_APPLY_WINDOW, parseDuration(applyWindow))));
    }

    private static URI peerUrl(String value) {
        URI peer = URI.create(value);
        if (peer.getHost() == null || peer.getUserInfo() != null || peer.getQuery() != null || peer.getFragment() != null
                || (peer.getPath() != null && !peer.getPath().matches("/*"))
                || !("http".equalsIgnoreCase(peer.getScheme()) || "https".equalsIgnoreCase(peer.getScheme()))) {
            throw new IllegalArgumentException(OPTION_PREFIX + OPT_PEER_URL
                    + " must be the other cluster's base URL without a path, query or fragment: " + value);
        }
        if ("http".equalsIgnoreCase(peer.getScheme())) {
            LOG.warnf("The option %s uses http, so the shared secret crosses the network in clear text; use https outside a test environment",
                    OPTION_PREFIX + OPT_PEER_URL);
        }
        return peer;
    }

    /** The key, or {@code null} after an {@code ERROR} line that names the option and never the value. */
    private static SecretKey encryptionKey(String value) {
        String option = OPTION_PREFIX + OPT_ENCRYPTION_KEY;
        if (blankToNull(value) == null) {
            LOG.errorf("Switchyard is not configured, so it captures nothing and rejects every apply request. Missing option: %s", option);
            return null;
        }
        try {
            return ItemCipher.parseKey(value);
        } catch (IllegalArgumentException e) {
            LOG.errorf("Switchyard is not configured, so it captures nothing and rejects every apply request. The option %s is %s; it takes a base64-encoded 256-bit key",
                    option, e.getMessage());
            return null;
        }
    }

    private static int positive(String option, String value) {
        int parsed = Integer.parseInt(value);
        if (parsed < 1) {
            throw new IllegalArgumentException(OPTION_PREFIX + option + " must be at least 1: " + value);
        }
        return parsed;
    }

    private static Duration positive(String option, Duration value) {
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(OPTION_PREFIX + option + " must be positive: " + value);
        }
        return value;
    }

    /** Parses {@code 300ms}, {@code 2s}, {@code 5m}, {@code 1h} or a plain number of milliseconds. */
    static Duration parseDuration(String value) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.endsWith("ms")) {
            return Duration.ofMillis(Long.parseLong(v.substring(0, v.length() - 2).trim()));
        }
        if (v.endsWith("s")) {
            return Duration.ofSeconds(Long.parseLong(v.substring(0, v.length() - 1).trim()));
        }
        if (v.endsWith("m")) {
            return Duration.ofMinutes(Long.parseLong(v.substring(0, v.length() - 1).trim()));
        }
        if (v.endsWith("h")) {
            return Duration.ofHours(Long.parseLong(v.substring(0, v.length() - 1).trim()));
        }
        return Duration.ofMillis(Long.parseLong(v));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    @Override
    public String toString() {
        return "SwitchyardConfig[cluster=" + cluster + ", proxyUrl=" + proxyUrl + ", dispatchTimeout=" + dispatchTimeout + ", resyncMaxEntries=" + resyncMaxEntries
                + ", captureRefreshInterval=" + captureRefreshInterval + ", outboxSendTimeout=" + outboxSendTimeout + ", outboxMaxRetryTime=" + outboxMaxRetryTime
                + ", peerUrl=" + peerUrl + ", directApplyWindow=" + directApplyWindow + ", keyId="
                + (encryptionKey == null ? null : ItemCipher.keyId(encryptionKey)) + "]";
    }
}
