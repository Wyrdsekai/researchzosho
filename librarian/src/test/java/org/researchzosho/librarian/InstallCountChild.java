package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.researchzosho.Version;
import org.researchzosho.VersionStandIns;

/**
 * A program of the install count's tests that ends as the command line does (System.exit, as Main), in a home and at a time it is given:
 * {@code short} reads the latest version as status's update line does, then waits for any check that started; {@code end} makes the check status makes after its output, waited
 * for the milliseconds given; {@code check} makes the day's check in the foreground (the parent ends it in the middle); {@code own} serves
 * as the stdio MCP server does, making its own check at once, for the milliseconds given.
 */
public final class InstallCountChild {
    private InstallCountChild() { }

    public static void main(String[] a) throws Exception {
        System.setProperty("user.home", a[0]);
        Config.invalidate();
        long at = Long.parseLong(a[3]);
        VersionStandIns.use("0.8.8", () -> at, a[1], a[2]);
        switch (a[4]) {
            case "short" -> { Version.latestCached(); VersionStandIns.settle(); }   // waits for a check it started, if it started one
            case "end" -> VersionStandIns.atTheEnd(Long.parseLong(a[5]));
            case "check" -> Version.checkIfDue();
            case "own" -> { VersionStandIns.sleeps(null, 0); InstallCount.servesMcp(); Thread.sleep(Long.parseLong(a[5])); }   // a stdio MCP server that lives this long
            default -> throw new IllegalArgumentException(a[4]);
        }
        System.exit(0);
    }
}
