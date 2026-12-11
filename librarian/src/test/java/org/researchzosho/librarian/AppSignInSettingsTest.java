package org.researchzosho.librarian;

import org.researchzosho.files.Keys;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The settings of sign-in from an assistant's own app (2026-12-05) and what the person who runs the service reads of it: each setting
 * by its name with its values checked, the line status and serve say (nothing where nothing was asked of it, so their lines are as
 * they were), and each connection under its account in {@code researchzosho accounts}.
 */
class AppSignInSettingsTest {
    /** What a library's line ends with: under the tests' switch every library is encrypted, and said so (stage 4a). */
    static final String ENC = Keys.switchEncryptsNew() ? "  encrypted" : "";

    final Map<String, String> settings = new LinkedHashMap<>();

    void set(String key, String value) { if (value == null) settings.remove(key); else settings.put(key, value); Config.provide(settings); }

    @AfterEach void stop() { Config.provide(Map.of()); }

    @Test
    void eachSettingIsKnownByItsNameAndItsValuesAreChecked() {
        Settings.Setting on = Settings.named("accounts_oauth"), days = Settings.named("accounts_oauth_idle_days"), sites = Settings.named("accounts_oauth_sites"),
                register = Settings.named("accounts_oauth_register"), limit = Settings.named("limit.register");
        for (Settings.Setting s : new Settings.Setting[]{on, days, sites, register, limit}) assertNotNull(s);
        assertEquals(AppSignIn.SETTING, on.key());
        assertEquals("", Settings.refuse(on, "off")); assertEquals("", Settings.refuse(on, "on"));
        assertEquals("accounts_oauth is one of on, off.", Settings.refuse(on, "maybe"));
        assertEquals("", Settings.refuse(days, "0")); assertEquals("", Settings.refuse(days, "30"));
        assertTrue(Settings.refuse(days, "two weeks").startsWith("accounts_oauth_idle_days is a number"), Settings.refuse(days, "two weeks"));
        assertEquals("", Settings.refuse(register, "off"));
        assertEquals("", Settings.refuse(limit, "30 per hour")); assertEquals("", Settings.refuse(limit, "off"));
        assertTrue(Settings.refuse(limit, "lots").contains("per second, minute, hour or day"));
        assertEquals("", Settings.refuse(sites, "assistant.example, localhost"));
        assertTrue(Settings.refuse(sites, "assistant.example/callback").contains("is not a host"));
        assertTrue(on.key().startsWith(AccountService.SETTING), "an accounts setting: set on a machine that serves accounts alone");
    }

    @Test
    void theLineStatusAndServeSayIsNothingUntilThereIsSomethingToSay() {
        assertEquals("", AppSignIn.statusLine(), "no address: the lines are as they were");
        set(AccountService.ADDRESS, "http://service.example");
        assertEquals("", AppSignIn.statusLine());
        set(AppSignIn.SETTING, "on");
        assertEquals("Apps: an assistant's own app does not sign in here, because accounts_address is not an https address with no path; a program uses a key.", AppSignIn.statusLine());
        set(AccountService.ADDRESS, "https://service.example/");
        assertEquals("Apps: an assistant's own app signs in at https://service.example/mcp (and https://service.example/rpc), through a router named in trusted_proxy that says it came over https; a connection unused for 14 days ends.", AppSignIn.statusLine());
        set(AppSignIn.IDLE_DAYS, "0"); set(AppSignIn.REGISTER, "off"); set(AppSignIn.SITES, "assistant.example, localhost");
        assertEquals("Apps: an assistant's own app signs in at https://service.example/mcp (and https://service.example/rpc), through a router named in trusted_proxy that says it came over https; a connection lasts until its person removes it; registration by request is off; only to assistant.example, localhost.", AppSignIn.statusLine());
        set(AppSignIn.IDLE_DAYS, "a fortnight");
        assertEquals(AppSignIn.IDLE_DAYS_UNSET, AppSignIn.idleDays(), "a value that is no number: the days unset");
        set(AppSignIn.SETTING, "off");
        assertEquals("Apps: an assistant's own app does not sign in here (accounts_oauth is off); a program uses a key.", AppSignIn.statusLine());
        assertFalse(AppSignIn.on());
    }

    @Test
    void theOperatorsListShowsEachConnectionUnderItsAccount(@TempDir Path tmp) throws Exception {
        set(AccountService.ROOT, tmp.resolve("accounts").toString());
        try (AccountStore store = AccountService.openStore()) {
            AccountService.Made ada = AccountService.newAccount(store, AccountService.root(), "Ada", "", false, "test");
            store.appCodePut("h", "{}", 1_000);
            assertTrue(store.appCodeRedeem("h", new AccountStore.AppConnection("C-1", ada.account().id(), ada.library().id(), "read", "rzc_x", "An assistant", "assistant.example", "https://service.example/mcp", 1_000, 1_000), "a1", 2_000, "r1", 1_000));
            assertTrue(store.appCodeRedeem("h2", new AccountStore.AppConnection("C-2", ada.account().id(), ada.library().id(), "write", "rzc_y", "", "", "https://service.example/rpc", 1_000, 1_000), "a2", 2_000, "r2", 1_000) == false, "no such code: nothing written");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        assertEquals(0, AccountsCli.run(new String[]{"researchzosho", "accounts", "list"}, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8)));
        String said = out.toString(StandardCharsets.UTF_8);
        assertTrue(said.contains("\n    ada  \"Ada\"  keeps it" + ENC + "\n    app \"An assistant\" (assistant.example), ada, reads, connected "), said);
    }
}
