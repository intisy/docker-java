package io.github.intisy.docker;

import java.io.IOException;

/**
 * Starts a native command with stderr merged into stdout. {@code wsl.exe} writes its own messages in
 * UTF-16 unless WSL_UTF8 is 1, so it is set, and one encoding covers them and the output. The Windows provider and the Windows
 * feature and elevation helpers start their commands through it, so a test can answer for the
 * system instead. The native Windows daemon and the Linux and macOS providers do not use it.
 *
 * @author Finn Birich
 */
interface ProcessStarter {

    ProcessStarter SYSTEM = command -> prepare(command).start();

    static ProcessBuilder prepare(String... command) {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("WSL_UTF8", "1");
        return builder;
    }

    Process start(String... command) throws IOException;
}
