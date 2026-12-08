// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;

import org.junit.jupiter.api.Test;

class KeycloakRootTest {

    private static final KeycloakRoot ROOT = root("http://kc-blue:8080/my-keycloak", "http://kc-green:8080/my-keycloak");

    @Test
    void takesThePathOfTheClusterUrls() {
        assertEquals(List.of("my-keycloak"), ROOT.segments());
        assertEquals(List.of("my-keycloak"), root("http://b/my-keycloak/", "http://g/my-keycloak").segments());
        assertEquals(List.of("apps", "my-keycloak"), root("https://b:8443/apps/my-keycloak", "https://g/apps/my-keycloak//").segments());
    }

    @Test
    void isTheRootWithoutAPath() {
        assertEquals(List.of(), root("http://b:8080", "http://g:8080/").segments());
        assertEquals("/realms/r/users", root("http://b", "http://g").strip("/realms/r/users"));
    }

    @Test
    void refusesDifferentPathsNamingBoth() {
        var e = assertThrows(IllegalStateException.class, () -> root("http://b/auth", "http://g/my-keycloak"));
        assertTrue(e.getMessage().contains("switchyard.clusters.blue.url") && e.getMessage().contains("/auth")
                && e.getMessage().contains("switchyard.clusters.green.url") && e.getMessage().contains("/my-keycloak"), e.getMessage());
        assertThrows(IllegalStateException.class, () -> root("http://b/my-keycloak", "http://g"));
    }

    @Test
    void refusesMalformedPaths() {
        for (String url : List.of("http://g/my-keycloak?x=1", "http://g/my-keycloak#f", "http://g/my%2Dkeycloak", "http://g/a/../my-keycloak",
                "http://g/./my-keycloak", "http://g/a//my-keycloak", "http://g/my-keycloak;x=1")) {
            var e = assertThrows(IllegalStateException.class, () -> root("http://b/my-keycloak", url), url);
            assertTrue(e.getMessage().contains("switchyard.clusters.green.url"), e.getMessage());
        }
    }

    @Test
    void removesTheRootFromEachFormThatBeginsWithIt() throws Exception {
        var expected = List.of("realms", "r", "switchyard", "apply");
        assertEquals(List.of(expected, expected), ROOT.forms("/my-keycloak/realms/r/switchyard/apply"));
        assertEquals(List.of(expected, expected), ROOT.forms("/foo/../my-keycloak/realms/r/switchyard/apply"));
        assertEquals(List.of(expected, expected), ROOT.forms("//my-keycloak/realms/r/switchyard/apply"));
        assertEquals(List.of(expected, expected), ROOT.forms("/my-keycloak;p=1/realms/r/switchyard/apply"));
        assertEquals(List.of(expected, expected), ROOT.forms("/my%2Dkeycloak/realms/r/switchyard/apply"));
    }

    @Test
    void keepsEveryOtherFormAsItIs() throws Exception {
        var outside = List.of("realms", "r", "switchyard", "apply");
        assertEquals(List.of(outside, outside), ROOT.forms("/realms/r/switchyard/apply"));
        assertEquals(List.of(outside, outside), ROOT.forms("/my-keycloak/%2e%2e/realms/r/switchyard/apply"));
        var sibling = List.of("my-keycloak-old", "realms", "r");
        assertEquals(List.of(sibling, sibling), ROOT.forms("/my-keycloak-old/realms/r"));
        // an encoded slash splits the prefix only in the decoded form
        assertEquals(List.of(List.of("my-keycloak/realms", "r"), List.of("realms", "r")), ROOT.forms("/my-keycloak%2Frealms/r"));
    }

    @Test
    void stripsTheRawPrefixOfWholeSegments() {
        assertEquals("/realms/r/protocol/openid-connect/token", ROOT.strip("/my-keycloak/realms/r/protocol/openid-connect/token"));
        assertEquals("", ROOT.strip("/my-keycloak"));
        assertEquals("/", ROOT.strip("/my-keycloak/"));
        assertEquals("/my-keycloak-old/realms/r", ROOT.strip("/my-keycloak-old/realms/r"));
        assertEquals("/realms/r", ROOT.strip("/realms/r"));
    }

    private static KeycloakRoot root(String blue, String green) {
        return KeycloakRoot.of(URI.create(blue), URI.create(green));
    }
}
