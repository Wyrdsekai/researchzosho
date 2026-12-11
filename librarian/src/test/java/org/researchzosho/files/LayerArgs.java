package org.researchzosho.files;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

/**
 * The file layer's own arguments of this process, for a program a test starts on a library of its own making: with the encryption switch
 * on, a library process the test starts must work on the same roots the same way (the program's own ChildLibraries passes every argument
 * on; a test's helper that starts a process by hand passes these). Empty when the switch is off, so the strict run is as it was.
 */
public final class LayerArgs {
    private LayerArgs() { }

    public static List<String> forAChild() {
        List<String> out = new ArrayList<>();
        if (!SealSwitch.on()) return out;
        for (String a : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (a.startsWith("-Djava.nio.file.spi.DefaultFileSystemProvider=") || a.startsWith("-Dresearchzosho.layer.")) out.add(a);
        }
        return out;
    }
}
