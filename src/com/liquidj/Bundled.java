package com.liquidj;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Tools shipped inside the packaged app, so it works on a PC with nothing installed. The package is a
 * folder: Liquid-J.exe, runtime\ (the JDK, javac included, which is java.home) and tools\git\
 * (PortableGit). When the IDE runs from the sources there is no package and the installed tools are used.
 */
final class Bundled {

    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    // The jpackage launcher sets this to the path of Liquid-J.exe.
    private static final String APP_PATH = System.getProperty("jpackage.app-path");

    private Bundled() {
    }

    /** The bundled git.exe, or "git" from PATH when there is none. */
    static String git() {
        Path home = gitHome();
        return home == null ? "git" : home.resolve("cmd").resolve("git.exe").toString();
    }

    /** PortableGit's folder (it holds cmd\git.exe and usr\bin\ls.exe), or null outside a package. */
    static Path gitHome() {
        if (!WINDOWS || APP_PATH == null || APP_PATH.isBlank()) {
            return null;
        }
        Path appDir = Path.of(APP_PATH).toAbsolutePath().getParent();
        Path home = appDir == null ? null : appDir.resolve("tools").resolve("git");
        return home != null && Files.isRegularFile(home.resolve("cmd").resolve("git.exe")) ? home : null;
    }
}
