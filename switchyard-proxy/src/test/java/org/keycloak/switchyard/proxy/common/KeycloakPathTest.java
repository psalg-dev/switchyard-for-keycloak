// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.routing.ExtensionPaths;

class KeycloakPathTest {

    private static final List<String> EXTENSION = List.of("realms", "r", "switchyard", "apply");

    @Test
    void yieldsTheNormalizedSegmentsOfBothForms() throws Exception {
        assertEquals(List.of(List.of("realms", "r", "users"), List.of("realms", "r", "users")),
                KeycloakPath.forms("/realms/r/users"));
    }

    @Test
    void dropsTheTrailingSlashAndRepeatedSlashes() throws Exception {
        assertForms(List.of("realms", "r", "users"), "/realms/r/users/");
        assertForms(List.of("realms", "r", "users"), "//realms//r//users");
        assertForms(List.of(), "/");
        assertForms(List.of(), "");
    }

    @Test
    void stripsMatrixParametersFromEverySegment() throws Exception {
        assertForms(List.of("admin", "realms", "r", "users"), "/admin;x=y/realms/r;y=z/users;a");
        assertForms(List.of("realms", "r", "users"), "/realms/;a/r/users");
    }

    @Test
    void resolvesDotSegmentsAlsoEncoded() throws Exception {
        assertForms(EXTENSION, "/realms/master/./../r/switchyard/apply");
        assertForms(EXTENSION, "/realms/r/x/../switchyard/apply");
        assertForms(EXTENSION, "/realms/r/x/%2e%2e/switchyard/apply");
        assertForms(EXTENSION, "/realms/r/%2E/switchyard/apply");
        assertForms(List.of(), "/../..");
    }

    @Test
    void decodesEncodedUnreservedCharacters() throws Exception {
        assertForms(List.of("realms", "a-b", "switchyard"), "/realms/a%2Db/%73witchyard");
        assertForms(List.of("realms", "r", "é"), "/realms/r/%c3%a9");
        assertEquals(List.of(List.of("realms", "r", "a;b"), List.of("realms", "r", "a")), KeycloakPath.forms("/realms/r/a%3Bb"));
    }

    @Test
    void anEncodedSlashSplitsOnlyTheDecodeThenSplitForm() throws Exception {
        assertEquals(List.of(List.of("realms", "r/switchyard", "apply"), EXTENSION), KeycloakPath.forms("/realms/r%2Fswitchyard/apply"));
        assertEquals(List.of(List.of("realms", "r", "x/../switchyard", "apply"), EXTENSION),
                KeycloakPath.forms("/realms/r/x%2F..%2Fswitchyard/apply"));
        assertEquals(List.of(List.of("realms", "r", "a/b"), List.of("realms", "r", "a", "b")), KeycloakPath.forms("/realms/r/a%2fb"));
    }

    @Test
    void doubleEncodingDecodesOnce() throws Exception {
        assertForms(List.of("realms", "r", "%73witchyard", "apply"), "/realms/r/%2573witchyard/apply");
    }

    @Test
    void keepsTheCase() throws Exception {
        assertForms(List.of("Realms", "r", "Switchyard"), "/Realms/r/Switchyard");
    }

    @Test
    void throwsForAPathThatDoesNotDecodeWhateverTheOtherFormSays() {
        for (String path : List.of("/realms/r/%zz/apply", "/realms/r/switchyard/%", "/realms/r/%c3/x", "/realms/r/%2",
                "/realms/r/switchyard/apply%", "/realms/r/%ff")) {
            assertThrows(KeycloakPath.MalformedPathException.class, () -> KeycloakPath.forms(path), path);
        }
    }

    @Test
    void extensionPathsMatchEveryForm() throws Exception {
        for (String path : List.of("/realms/master/switchyard/apply", "/realms/master/switchyard/", "/realms/master/switchyard",
                "/admin/realms/r/switchyard/resync", "/admin/realms/r/switchyard", "/realms/r/%73witchyard/apply",
                "/realms/a%2Db/switchyard/apply", "/realms/master/./switchyard/apply", "/realms/r/x/../switchyard/apply",
                "/realms/r/x/%2e%2e/switchyard/apply", "/realms/r/x%2F..%2Fswitchyard/apply", "/realms/r%2Fswitchyard/apply",
                "//realms//r//switchyard/apply", "/realms/r/switchyard;a=b/apply", "/realms;x=y/r/switchyard/apply",
                "/admin;x=y/realms/r;y=z/switchyard/resync", "/admin/./realms/r/switchyard/resync", "/admin//realms/r//switchyard",
                "/admin/realms/r/%73witchyard/resync", "/realms/r/switchyard%3Ba=b/apply")) {
            assertTrue(ExtensionPaths.matches(KeycloakRoot.ROOT, path), path);
        }
    }

    @Test
    void extensionPathsDoNotMatchTheOthers() throws Exception {
        for (String path : List.of("/realms/master/switchyardx", "/realms/r/protocol/openid-connect/token", "/admin/realms/r/users",
                "/realms/switchyard/account", "/admin/realms/switchyard/users", "/admin/realms/r/users/switchyard",
                "/realms/r/x/switchyard", "/realms/r/%2573witchyard/apply", "/realms/r/a%2Fb", "/Realms/r/switchyard/apply")) {
            assertFalse(ExtensionPaths.matches(KeycloakRoot.ROOT, path), path);
        }
    }

    private static void assertForms(List<String> expected, String rawPath) throws Exception {
        assertEquals(List.of(expected, expected), KeycloakPath.forms(rawPath), rawPath);
    }
}
