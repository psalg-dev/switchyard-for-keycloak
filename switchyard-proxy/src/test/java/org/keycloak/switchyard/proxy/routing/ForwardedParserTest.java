// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.routing.ForwardedParser.Client;

class ForwardedParserTest {

    private static final TrustedProxies TRUSTED = TrustedProxies.parse(List.of("10.0.0.0/8", "fd00::/8"));

    private static Optional<Client> forwarded(String... headers) {
        return ForwardedParser.forwarded(List.of(headers), TRUSTED);
    }

    private static Optional<Client> xForwarded(List<String> forValues, List<String> proto, List<String> host) {
        return ForwardedParser.xForwarded(forValues, proto, host, List.of(), List.of(), List.of(), TRUSTED);
    }

    private static Optional<Client> xForwarded(String proto, String host, String port, String ssl, String prefix) {
        return ForwardedParser.xForwarded(List.of("192.0.2.1"), proto == null ? List.of() : List.of(proto), host == null ? List.of() : List.of(host),
                port == null ? List.of() : List.of(port), ssl == null ? List.of() : List.of(ssl), prefix == null ? List.of() : List.of(prefix), TRUSTED);
    }

    @Test
    void readsASingleElement() {
        assertEquals(Optional.of(new Client("192.0.2.1", "https", "idp.example.org")),
                forwarded("for=192.0.2.1;proto=https;host=idp.example.org"));
        assertEquals(Optional.of(new Client("192.0.2.1", null, null)), forwarded("For=192.0.2.1"));
    }

    @Test
    void readsQuotedValuesIpv6InBracketsAndPorts() {
        assertEquals(Optional.of(new Client("2001:db8::1", "http", "idp.example.org:8443")),
                forwarded("for=\"[2001:db8::1]:4711\"; proto=HTTP; host=\"idp.example.org:8443\""));
        assertEquals(Optional.of(new Client("192.0.2.1", null, "[2001:db8::2]:443")),
                forwarded("for=\"192.0.2.1:80\";host=\"[2001:db8::2]:443\""));
        assertEquals(Optional.of(new Client("192.0.2.1", null, null)), forwarded("for=\"192\\.0.2.1\""));
    }

    @Test
    void walksSeveralElementsFromRightToLeftAcrossHeaders() {
        assertEquals(Optional.of(new Client("192.0.2.2", "https", "b.example")),
                forwarded("for=192.0.2.1;proto=http;host=a.example, for=192.0.2.2;proto=https;host=b.example",
                        "for=\"[fd00::1]\";proto=http, for=10.0.0.1"));
        assertEquals(Optional.of(new Client("10.0.0.1", "https", null)),
                forwarded("for=10.0.0.1;proto=https,for=10.0.0.2;proto=http"), "all trusted: the leftmost");
        assertEquals(Optional.of(new Client("192.0.2.1", null, null)),
                forwarded("for=192.0.2.9;by=\"a,b\", for=192.0.2.1"), "a quoted comma does not split elements");
    }

    @Test
    void rejectsMalformedForwardedHeaders() {
        for (String header : new String[] {"", "for", "for=", "=1.2.3.4", "for=1.2.3.4;for=5.6.7.8", "for=\"1.2.3.4", "for=1.2.3.4,",
                "for=1.2.3.4;;proto=http", "for=[2001:db8::1]", "for=\"2001:db8::1\"", "for=unknown", "for=_hidden",
                "for=1.2.3.4;proto=ftp", "for=1.2.3.4;host=\"a b\"", "for=1.2.3.4 proto=http", "proto=https", "for=1.2.3.4, proto=https",
                "for=999.1.1.1", "for=\"1.2.3.4\\\""}) {
            assertTrue(forwarded(header).isEmpty(), header);
        }
        assertTrue(ForwardedParser.forwarded(List.of(), TRUSTED).isEmpty());
    }

    @Test
    void readsXForwardedHeaders() {
        assertEquals(Optional.of(new Client("192.0.2.1", "https", "idp.example.org")),
                xForwarded(List.of("192.0.2.1"), List.of("https"), List.of("idp.example.org")));
        assertEquals(Optional.of(new Client("2001:db8::1", "http", "b.example:8443")),
                xForwarded(List.of("198.51.100.1, 2001:db8::1", "[fd00::2]:80, 10.0.0.1:1234"), List.of("https", "ftp, http"),
                        List.of("a.example, b.example:8443")));
        assertEquals(Optional.of(new Client("10.0.0.1", null, null)), xForwarded(List.of("10.0.0.1, 10.0.0.2"), List.of(), List.of()));
    }

    @Test
    void appliesPortSslAndPrefixInTheOrderOfQuarkus() {
        assertEquals(Optional.of(new Client("192.0.2.1", "https", "idp.example:8443")), xForwarded("https", "idp.example:443", "8443", null, null));
        assertEquals(Optional.of(new Client("192.0.2.1", "https", "idp.example")), xForwarded("https", "idp.example:8080", "443", null, null));
        assertEquals(Optional.of(new Client("192.0.2.1", null, "[2001:db8::2]:8443")), xForwarded(null, "[2001:db8::2]:80", "8443", null, null));
        assertEquals(Optional.of(new Client("192.0.2.1", "https", "idp.example")), xForwarded(null, "idp.example:443", null, "ON", null));
        assertEquals(Optional.of(new Client("192.0.2.1", "https", "idp.example")), xForwarded("http", "idp.example:443", null, "on", null));
        assertEquals(Optional.of(new Client("192.0.2.1", "https", "idp.example", "auth/kc")), xForwarded("https", "idp.example", null, null, "//auth/kc/"));
    }

    @Test
    void takesTheLastPrefixWhichTheTrustedProxyAppended() {
        assertEquals(Optional.of(new Client("192.0.2.1", null, null, "auth")), ForwardedParser.xForwarded(List.of("192.0.2.1"), List.of(), List.of(),
                List.of(), List.of(), List.of("/forged, /other", "/auth"), TRUSTED));
    }

    @Test
    void ignoresMalformedPortSslAndPrefix() {
        for (String port : new String[] {"0", "65536", "x", "-1", "8 0"}) {
            assertEquals(Optional.of(new Client("192.0.2.1", "http", "idp.example:81")), xForwarded("http", "idp.example:81", port, null, null), port);
        }
        assertEquals(Optional.of(new Client("192.0.2.1", "http", "idp.example")), xForwarded("http", "idp.example", null, "off", null));
        for (String prefix : new String[] {"/", "a b", "a\r\nX: y", "a//b", "/../x", "a?b", "a#b", "%zz", "a\\b"}) {
            assertEquals(Optional.of(new Client("192.0.2.1", "http", "idp.example")), xForwarded("http", "idp.example", null, null, prefix), prefix);
        }
    }

    @Test
    void rejectsMissingOrMalformedXForwardedHeaders() {
        assertTrue(xForwarded(List.of(), List.of("https"), List.of("a.example")).isEmpty());
        for (String value : new String[] {"", "1.2.3.4,", "unknown", "1.2.3.4, example.org", "[2001:db8::1", "1.2.3.4:x"}) {
            assertTrue(xForwarded(List.of(value), List.of(), List.of()).isEmpty(), value);
        }
        assertTrue(xForwarded(List.of("1.2.3.4"), List.of("gopher"), List.of()).isEmpty());
        assertTrue(xForwarded(List.of("1.2.3.4"), List.of(), List.of("a.example/evil")).isEmpty());
    }
}
