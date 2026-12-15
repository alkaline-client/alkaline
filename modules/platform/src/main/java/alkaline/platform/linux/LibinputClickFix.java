package alkaline.platform.linux;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * The one-click fix for libinput's mouse button debouncing on Linux.
 *
 * <p>Alkaline reads the mouse the way Minecraft does, through the window system's events. On Linux the display
 * server (an X server or a Wayland compositor) reads the mouse through libinput, whose debouncing drops a release
 * and the following press when they arrive within 25 ms of the previous button event. Fast butterfly and drag
 * clicking produce exactly that, so those clicks never reach any application. libinput runs inside the display
 * server, so no application can substitute a patched copy; its supported switch is the {@code ModelBouncingKeys}
 * device quirk, which upstream itself sets for some mice. The bundled script adds that quirk for all mice to
 * {@code /etc/libinput/local-overrides.quirks} between markers, and removes exactly that section again. Both need
 * administrator rights, requested through polkit's {@code pkexec}; a launcher can offer them as one button.
 */
public final class LibinputClickFix {
    public enum Status {
        /** The quirk section is present; libinput applies it to mice added after it was written. */
        INSTALLED,
        NOT_INSTALLED,
        /** Not Linux, or no libinput quirks database: nothing to fix. */
        UNSUPPORTED
    }

    public static final Path OVERRIDES = Path.of("/etc/libinput/local-overrides.quirks");
    /** The marker line the script writes; must match {@code alkaline-click-fix.sh}. */
    static final String MARKER = "# >>> Alkaline click fix >>>";
    private static final Path QUIRKS_DATABASE = Path.of("/usr/share/libinput");
    private static final String SCRIPT = "alkaline-click-fix.sh";
    /** The launcher's access token variable (AccountManager.TOKEN_VARIABLE in the client module). */
    private static final String ACCESS_TOKEN_VARIABLE = "ALKALINE_ACCESS_TOKEN";

    private LibinputClickFix() {
    }

    public static Status status() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux")
                || !Files.isDirectory(QUIRKS_DATABASE)) {
            return Status.UNSUPPORTED;
        }
        return status(OVERRIDES);
    }

    static Status status(Path overrides) {
        try {
            return Files.isRegularFile(overrides) && Files.readAllLines(overrides).contains(MARKER)
                    ? Status.INSTALLED : Status.NOT_INSTALLED;
        } catch (IOException unreadable) {
            return Status.NOT_INSTALLED;
        }
    }

    /**
     * Installs ({@code true}) or removes the quirk through {@code pkexec}, which asks for an administrator's
     * password in the desktop's own dialog. Blocks until the script exits; returns its exit code (126 or 127 when
     * the request was dismissed or polkit is unavailable). Output goes to this process's standard streams.
     *
     * <p>The script reaches the root shell on its standard input, never through a file: a file the user owns could
     * be rewritten by any of the user's processes while the password dialog is open, and would then run as root.
     */
    public static int apply(boolean install) throws IOException, InterruptedException {
        byte[] script;
        try (InputStream input = LibinputClickFix.class.getResourceAsStream(SCRIPT)) {
            if (input == null) {
                throw new IOException("The click fix script is missing from the build.");
            }
            script = input.readAllBytes();
        }
        ProcessBuilder builder = new ProcessBuilder(command(install))
                .redirectInput(ProcessBuilder.Redirect.PIPE)
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        // The launcher's Minecraft access token has no business in a root shell (pkexec clears it too).
        builder.environment().remove(ACCESS_TOKEN_VARIABLE);
        Process process = builder.start();
        // The script is far smaller than a pipe's buffer, so this returns before the password is entered.
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(script);
        } catch (IOException dismissed) {
            // pkexec exited (dismissed or unavailable) before taking the script; its exit code says so.
        }
        return process.waitFor();
    }

    /** The privileged command line: the system shell runs the script it reads from standard input. */
    static List<String> command(boolean install) {
        return List.of("pkexec", "/bin/sh", "-s", install ? "install" : "remove");
    }
}
