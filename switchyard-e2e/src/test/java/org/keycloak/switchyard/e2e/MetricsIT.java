// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The names of the metrics against a scrape of each cluster's node and of the proxy: the reference page lists them with their types, and the
 * dashboard and the alert rules use only names that a scrape shows (R-TST-5, R-TST-6, R-MET-20, D-220).
 */
class MetricsIT {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path ROOT = Path.of(System.getProperty("switchyard.root", ".."));
    private static final Path REFERENCE = ROOT.resolve("docs/reference.md");
    private static final Path DASHBOARD = ROOT.resolve("examples/metrics/grafana/switchyard.json");
    private static final Path RULES = ROOT.resolve("examples/metrics/prometheus/switchyard-rules.yaml");
    private static final Set<String> SUFFIXES = Set.of("_bucket", "_sum", "_count", "_max");
    /** Names that the dashboard or the rules use before any scrape shows them, such as the metrics of a later feature. */
    private static final Set<String> LATER = Set.of();
    /** What a query holds besides metric names, once strings, matchers, ranges, label lists and Grafana variables are removed. */
    private static final Set<String> NOT_METRICS = Set.of("sum", "min", "max", "avg", "count", "rate", "increase", "deriv", "histogram_quantile",
            "and", "or", "unless", "bool", "offset");
    private static final Pattern VALUE_ID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private static SwitchyardEnvironment environment;
    private static ProxyNode proxy;
    private static KeycloakNode blue;
    private static AdminClient adminViaProxy;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
        proxy = environment.proxy();
        blue = environment.blueNode();
        adminViaProxy = new AdminClient(proxy.publicUrl(), environment.secrets().adminClientSecret());
        causeWrites();
    }

    /**
     * The counters tagged by rule or key exist only after a write: a refused write by a rule and one without a rule count while Switchyard records,
     * and an unknown write that is forwarded counts while it sleeps. The capture state is back at recording afterwards.
     */
    private static void causeWrites() {
        if (!"RECORDING".equals(proxy.status().path("capture").asText())) {
            proxy.capture("RECORDING");
        }
        awaitCapture("RECORDING");
        TestUser user = createUser(blue);
        awaitDelivered();
        String unknown = REALM_PATH + "/switchyard-test/users/" + user.id() + "/attributes/lastName";
        assertEquals(409, adminViaProxy.send("POST", REALM_PATH + "/roles", "{\"name\":\"metrics-refused\"}").statusCode());
        assertEquals(409, adminViaProxy.send("PUT", unknown, "Refused").statusCode());
        proxy.capture("SLEEPING");
        try {
            awaitCapture("SLEEPING");
            assertEquals(204, adminViaProxy.send("PUT", unknown, "Forwarded").statusCode());
        } finally {
            proxy.capture("RECORDING");
            awaitCapture("RECORDING");
        }
    }

    @Test
    void referencePageListsEveryMetricWithItsType() throws IOException {
        Map<String, String> extension = new TreeMap<>(types(scrape(blue.managementUrl() + "/metrics"), "switchyard_"));
        Map<String, String> greenExtension = types(scrape(environment.greenNode().managementUrl() + "/metrics"), "switchyard_");
        assertEquals(extension, greenExtension, "both clusters' nodes expose the same metrics");
        Map<String, String> proxyMetrics = types(scrape(proxy.managementUrl() + "/q/metrics"), "switchyard_");

        List<String> lines = Files.readAllLines(REFERENCE);
        assertEquals(documented(lines, "### The extension"), extension, "the extension's metrics on the reference page and in a scrape");
        assertEquals(documented(lines, "### The proxy"), proxyMetrics, "the proxy's metrics on the reference page and in a scrape");
    }

    @Test
    void dashboardAndRulesUseOnlyNamesOfAScrape() throws IOException {
        Set<String> known = new TreeSet<>();
        for (String body : List.of(scrape(blue.managementUrl() + "/metrics"), scrape(environment.greenNode().managementUrl() + "/metrics"),
                scrape(proxy.managementUrl() + "/q/metrics"))) {
            known.addAll(types(body, "").keySet());
        }
        known.addAll(LATER);

        List<String> problems = new ArrayList<>();
        for (String query : dashboardQueries(MAPPER.readTree(Files.readString(DASHBOARD)))) {
            for (String name : names(query)) {
                if (!isKnown(name, known)) {
                    problems.add("the dashboard uses " + name + " in " + query);
                }
            }
        }
        for (String query : ruleExpressions(Files.readAllLines(RULES))) {
            for (String name : names(query)) {
                if (!isKnown(name, known)) {
                    problems.add("the rules use " + name + " in " + query.strip());
                }
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
        // the nodes start with --http-metrics-histograms-enabled (R-TST-5)
        assertTrue(known.contains("http_server_requests_seconds"), "Keycloak's request histogram");
        assertTrue(known.contains("process_uptime_seconds"), "the process uptime");
    }

    /**
     * Each outbox and direct-send selector of the dashboard and the rules matches a series of a real scrape of a node of each cluster, apart from the
     * {@code cluster} label, which the scrape configuration adds (R-MET-28, R-MET-30 to R-MET-32); the dashboard has a stat panel for each cluster and status.
     */
    @Test
    void outboxSelectorsMatchScrapedSeries() throws IOException {
        Map<String, List<String>> scrapes = new TreeMap<>();
        scrapes.put("BLUE", outboxLines(scrape(blue.managementUrl() + "/metrics")));
        scrapes.put("GREEN", outboxLines(scrape(environment.greenNode().managementUrl() + "/metrics")));
        List<String> queries = new ArrayList<>(dashboardQueries(MAPPER.readTree(Files.readString(DASHBOARD))));
        queries.addAll(ruleExpressions(Files.readAllLines(RULES)));
        Pattern selector = Pattern.compile("(switchyard_(?:outbox|direct_send)_\\w+)(?:\\{([^}]*)})?");
        Pattern matcher = Pattern.compile("(\\w+)=\"([^\"]*)\"");
        Set<String> used = new TreeSet<>();
        List<String> problems = new ArrayList<>();
        for (String query : queries) {
            Matcher found = selector.matcher(query);
            while (found.find()) {
                used.add(found.group(1));
                List<String> labels = new ArrayList<>();
                if (found.group(2) != null) {
                    Matcher label = matcher.matcher(found.group(2));
                    while (label.find()) {
                        if (!label.group(1).equals("cluster")) {
                            labels.add(label.group());
                        }
                    }
                }
                scrapes.forEach((cluster, lines) -> {
                    boolean matches = lines.stream().anyMatch(line -> {
                        int brace = line.indexOf('{');
                        int space = line.indexOf(' ');
                        String name = line.substring(0, brace > 0 && brace < space ? brace : space);
                        return name.equals(found.group(1)) && labels.stream().allMatch(line::contains);
                    });
                    if (!matches) {
                        problems.add("no series in the scrape of a " + cluster + " node matches " + found.group() + " in " + query.strip());
                    }
                });
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
        assertEquals(Set.of("switchyard_outbox_entries", "switchyard_outbox_oldest_age_seconds", "switchyard_outbox_oldest_pending_age_seconds",
                "switchyard_outbox_written_total", "switchyard_outbox_sent_total", "switchyard_outbox_dead_lettered_total",
                "switchyard_outbox_removed_total", "switchyard_direct_send_attempts_total"), used, "the outbox and direct-send names that the queries use");

        List<String> dashboard = dashboardQueries(MAPPER.readTree(Files.readString(DASHBOARD)));
        for (String cluster : List.of("BLUE", "GREEN")) {
            for (String status : List.of("pending", "dead_letter")) {
                assertTrue(dashboard.stream().anyMatch(query -> query.contains("switchyard_outbox_entries{cluster=\"" + cluster + "\"")
                        && query.contains("status=\"" + status + "\"")), "a panel of " + cluster + "'s " + status + " entries");
            }
        }
    }

    private static List<String> outboxLines(String scrape) {
        return scrape.lines().filter(line -> line.startsWith("switchyard_outbox_") || line.startsWith("switchyard_direct_send_")).toList();
    }

    /** The replication lag carries the trace of a delivery as its exemplar, which OpenMetrics, the format of a scrape without an Accept header, shows (D-230). */
    @Test
    void replicationLagHasTheExemplarOfADelivery() {
        assertTrue(scrape(proxy.managementUrl() + "/q/metrics").lines()
                        .anyMatch(line -> line.startsWith("switchyard_replication_lag_seconds_bucket{") && line.contains(" # {span_id=\"")),
                "a bucket of the replication lag with an exemplar");
    }

    @Test
    void proxyTagsHoldNoIdNoPathAndNoSecret() {
        Secrets secrets = environment.secrets();
        List<String> secretValues = List.of(secrets.switchyardSecret(), secrets.adminPassword(), secrets.clientSecret(), secrets.adminClientSecret());
        List<String> problems = new ArrayList<>();
        Pattern tag = Pattern.compile("(\\w+)=\"((?:[^\"\\\\]|\\\\.)*)\"");
        scrape(proxy.managementUrl() + "/q/metrics").lines().filter(line -> line.startsWith("switchyard_")).forEach(line -> {
            Matcher matcher = tag.matcher(line);
            while (matcher.find()) {
                String value = matcher.group(2);
                if (matcher.group(1).equals("le")) {
                    continue;
                }
                if (VALUE_ID.matcher(value).find() || value.startsWith("/") || secretValues.stream().anyMatch(value::contains)) {
                    problems.add(line);
                }
            }
        });
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    private static Map<String, String> documented(List<String> lines, String heading) {
        Map<String, String> metrics = new TreeMap<>();
        boolean inMetrics = false;
        boolean inSubsection = false;
        for (String line : lines) {
            if (line.startsWith("## ")) {
                inMetrics = line.equals("## Metrics");
                inSubsection = false;
            } else if (line.startsWith("### ")) {
                inSubsection = line.equals(heading);
            } else if (inMetrics && inSubsection && line.startsWith("| `")) {
                String[] cells = line.split("\\|");
                metrics.put(cells[1].trim().replace("`", ""), cells[2].trim());
            }
        }
        return metrics;
    }

    /** The families of a scrape from their {@code # TYPE} lines, with the type and {@code _total} on a counter's name, as its series have; a family's {@code _max} gauge is no family of its own. */
    private static Map<String, String> types(String scrape, String prefix) {
        Map<String, String> types = new TreeMap<>();
        scrape.lines().filter(line -> line.startsWith("# TYPE " + prefix)).forEach(line -> {
            String[] parts = line.split(" ");
            types.put(parts[3].equals("counter") && !parts[2].endsWith("_total") ? parts[2] + "_total" : parts[2], parts[3]);
        });
        types.keySet().removeIf(name -> name.endsWith("_max") && types.containsKey(name.substring(0, name.length() - 4)));
        return types;
    }

    private static boolean isKnown(String name, Collection<String> families) {
        if (families.contains(name)) {
            return true;
        }
        // a histogram's or summary's series add a suffix to the family's name
        return SUFFIXES.stream().anyMatch(suffix -> name.endsWith(suffix) && families.contains(name.substring(0, name.length() - suffix.length())));
    }

    /** The metric names of a query: what is left after strings, matchers, ranges, label lists and Grafana variables, minus functions and keywords. */
    static Set<String> names(String query) {
        String bare = query.replaceAll("\"(?:[^\"\\\\]|\\\\.)*\"", "")
                .replaceAll("\\{[^}]*}", "")
                .replaceAll("\\[[^\\]]*]", "")
                .replaceAll("\\b(?:by|without|on|ignoring|group_left|group_right)\\s*\\([^)]*\\)", "")
                .replaceAll("\\$\\{?\\w+}?", "");
        Set<String> names = new TreeSet<>();
        Matcher matcher = Pattern.compile("[a-zA-Z_:][a-zA-Z0-9_:]*").matcher(bare);
        while (matcher.find()) {
            if (!NOT_METRICS.contains(matcher.group())) {
                names.add(matcher.group());
            }
        }
        return names;
    }

    /** The queries of every panel, nested ones in rows included, of the annotations and of the variables. */
    private static List<String> dashboardQueries(JsonNode dashboard) {
        List<String> queries = new ArrayList<>();
        collectQueries(dashboard, queries);
        return queries;
    }

    private static void collectQueries(JsonNode node, List<String> queries) {
        if (node.isObject()) {
            node.fields().forEachRemaining(field -> {
                if (field.getKey().equals("expr") && field.getValue().isTextual()) {
                    queries.add(field.getValue().asText());
                } else if (field.getKey().equals("query") && field.getValue().isTextual() && field.getValue().asText().contains("switchyard_")) {
                    queries.add(field.getValue().asText());
                } else {
                    collectQueries(field.getValue(), queries);
                }
            });
        } else if (node.isArray()) {
            node.forEach(child -> collectQueries(child, queries));
        }
    }

    /** The {@code expr:} values of a rules file, inline or as a block scalar. */
    private static List<String> ruleExpressions(List<String> lines) {
        List<String> expressions = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String trimmed = line.stripLeading();
            if (!trimmed.startsWith("expr:")) {
                continue;
            }
            String value = trimmed.substring("expr:".length()).strip();
            if (!value.equals("|") && !value.equals(">")) {
                expressions.add(value);
                continue;
            }
            int indent = line.length() - trimmed.length();
            StringBuilder block = new StringBuilder();
            for (int j = i + 1; j < lines.size() && (lines.get(j).isBlank() || lines.get(j).length() - lines.get(j).stripLeading().length() > indent); j++) {
                block.append(lines.get(j)).append('\n');
            }
            expressions.add(block.toString());
        }
        return expressions;
    }

    private static String scrape(String url) {
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), url);
            return response.body();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void awaitCapture(String state) {
        Await.until(TIMEOUT, "both clusters " + state, () -> {
            JsonNode targets = proxy.status().get("targets");
            return state.equals(targets.get("BLUE").get("capture").path("state").asText())
                    && state.equals(targets.get("GREEN").get("capture").path("state").asText());
        });
    }
}
