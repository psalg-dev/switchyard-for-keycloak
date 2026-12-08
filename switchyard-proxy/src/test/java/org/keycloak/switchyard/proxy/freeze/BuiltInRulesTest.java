// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.switchyard.proxy.common.KeycloakPath;
import org.keycloak.switchyard.proxy.freeze.WriteRules.Category;
import org.keycloak.switchyard.proxy.freeze.WriteRules.Rule;

class BuiltInRulesTest {

    private static final WriteRules RULES = WriteRules.builtin();

    private static Optional<Rule> classify(String method, String rawPath) throws Exception {
        Rule frozen = null;
        Rule open = null;
        for (List<String> form : KeycloakPath.forms(rawPath)) {
            Optional<Rule> rule = RULES.match(method, form);
            if (rule.isEmpty()) {
                return Optional.empty();
            }
            if (rule.get().category() == Category.FROZEN) {
                frozen = frozen == null ? rule.get() : frozen;
            } else {
                open = rule.get();
            }
        }
        return Optional.ofNullable(frozen != null ? frozen : open);
    }

    @ParameterizedTest
    @ValueSource(strings = {"26.6", "26.7", "26.8"})
    void everyListedWriteIsClassifiedAsExpected(String version) throws Exception {
        List<String> mismatches = new ArrayList<>();
        int lines = 0;
        try (InputStream in = BuiltInRulesTest.class.getResourceAsStream("/write-endpoints/" + version + ".txt")) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                lines++;
                String[] parts = line.split(" ");
                String expected = parts[0];
                String path = parts[2].replaceAll("\\{[^}]*}", "sample");
                Optional<Rule> rule = classify(parts[1], path);
                String actual = rule.map(r -> r.category().name().toLowerCase(Locale.ROOT)).orElse("unknown");
                if (!expected.equals(actual)) {
                    mismatches.add(line + " -> " + actual + rule.map(r -> " by " + r.name()).orElse(""));
                }
            }
        }
        assertTrue(lines > 300, "lines read: " + lines);
        assertEquals(List.of(), mismatches, version + " mismatches");
    }

    @Test
    void frozenRulesCarryTheirCodeAndStyle() throws Exception {
        Rule uma = classify("POST", "/realms/r/authz/protection/resource_set").orElseThrow();
        assertEquals("UMA_FREEZE", uma.code());
        assertEquals("oauth", uma.errorStyle());

        Rule accountResources = classify("PUT", "/realms/r/account/resources/x/permissions").orElseThrow();
        assertEquals("UMA_FREEZE", accountResources.code());
        assertNull(accountResources.errorStyle());

        Rule registration = classify("POST", "/realms/r/clients-registrations/default").orElseThrow();
        assertEquals("STRUCTURAL_FREEZE", registration.code());
        assertEquals("oauth", registration.errorStyle());

        Rule stream = classify("POST", "/realms/r/ssf/transmitter/streams").orElseThrow();
        assertEquals("STRUCTURAL_FREEZE", stream.code());
        assertEquals("oauth", stream.errorStyle());
        assertEquals(403, stream.response().status());

        Rule admin = classify("DELETE", "/admin/realms/r/clients/c").orElseThrow();
        assertEquals("STRUCTURAL_FREEZE", admin.code());
        assertNull(admin.errorStyle());
    }

    @Test
    void everyFrozenRuleHasACode() {
        for (Rule rule : RULES.rules()) {
            if (rule.category() == Category.FROZEN) {
                assertTrue(rule.code() != null, rule.name());
            }
        }
    }

    @Test
    void customExtensionsAndOtherPrefixesAreUnknown() throws IOException, Exception {
        assertTrue(classify("POST", "/realms/r/my-extension/x").isEmpty());
        assertTrue(classify("POST", "/admin/realms/r/my-extension/x").isEmpty());
        assertTrue(classify("POST", "/admin/other").isEmpty());
    }

    @Test
    void anEncodedPathCannotTurnAFrozenWriteOpen() throws Exception {
        assertEquals(Category.FROZEN, classify("POST", "/admin/realms/r/users%2Fprofile/../clients").orElseThrow().category());
        assertEquals(Category.FROZEN, classify("PUT", "/admin//realms/r/users/profile").orElseThrow().category());
    }
}
