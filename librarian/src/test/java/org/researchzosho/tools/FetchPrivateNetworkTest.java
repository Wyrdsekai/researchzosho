package org.researchzosho.tools;

import java.net.URI;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A library at home may read its own network; a library behind a trusted proxy may not, unless the keeper says so. */
class FetchPrivateNetworkTest {

    @Test
    void theRuleFollowsTheSettingAndElseTheProxy() {
        assertFalse(Fetch.denyPrivate("", ""), "at home, with nothing set, the own network is readable");
        assertTrue(Fetch.denyPrivate("", "10.0.0.0/8"), "behind a trusted proxy, with nothing set, it is not");
        assertFalse(Fetch.denyPrivate("allow", "10.0.0.0/8"), "the keeper's allow wins behind a proxy");
        assertTrue(Fetch.denyPrivate("deny", ""), "the keeper's deny wins at home");
        assertTrue(Fetch.denyPrivate(" DENY ", null));
    }

    @Test
    void everyPrivateRangeIsRefusedWhenTheRuleSaysSo() {
        for (String u : new String[]{"http://10.1.2.3/", "http://172.20.0.5/", "http://192.168.1.10/", "http://100.101.102.103/", "http://[fd12:3456::1]/"}) {
            String why = Fetch.refusal(URI.create(u), true);
            assertNotNull(why, u + " is a private address");
            assertTrue(why.contains("private network"), why);
            assertNull(Fetch.refusal(URI.create(u), false), u + " is readable at home");
        }
        assertNull(Fetch.refusal(URI.create("http://100.128.0.1/"), true), "100.128/9 is outside the shared range");
        assertNull(Fetch.refusal(URI.create("http://93.184.215.14/"), true), "a public address stays readable");
    }

    @Test
    void theMetadataAddressIsRefusedAtHomeToo() {
        assertNotNull(Fetch.refusal(URI.create("http://169.254.169.254/latest/meta-data/"), false), "link-local is never fetched");
    }

    @Test
    void refusesBackslashAuthorityUserinfoAndBrowserNumericSsrfSpellings() {
        // Backslash and encoded backslash in authority cause WHATWG vs RFC 3986 host confusion
        assertNotNull(Fetch.refusal(URI.create("http://127.0.0.1%5c@example.com/"), false));
        assertNotNull(Fetch.refusal(URI.create("http://127.0.0.1@example.com/"), false));
        assertNotNull(Fetch.refusal(URI.create("http://user:pass@example.com/"), false));
        IllegalArgumentException raw = assertThrows(
                IllegalArgumentException.class, () -> Fetch.checkRawUrl("http://127.0.0.1\\@example.com/path"));
        assertTrue(raw.getMessage().contains("backslash"), raw.getMessage());

        // WHATWG shorthand, octal, and hex IPv4 spellings resolve to refused ranges without DNS
        for (String host : new String[]{"127.1", "0177.0.0.1", "0x7f000001", "0x7f.0.0.1", "169.254.43518", "012.0.0.1", "10.1"}) {
            assertNotNull(Addresses.browserNumeric(host), "browserNumeric parses " + host);
            assertNotNull(Fetch.refusal(URI.create("http://" + host + "/"), true), host + " must be refused");
        }
        assertNull(Addresses.browserNumeric("example.com"), "ordinary hostnames return null");
    }
}
