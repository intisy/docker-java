package io.github.intisy.docker;

import java.io.IOException;

/**
 * Starts a native command with stderr merged into stdout. The Windows provider and the Windows
 * feature and elevation helpers start their commands through it, so a test can answer for the
 * system instead. The native Windows daemon and the Linux and macOS providers do not use it.
 *
 * @author Finn Birich
 */
interface ProcessStarter {

    ProcessStarter SYSTEM = command -> new ProcessBuilder(command).redirectErrorStream(true).start();

    Process start(String... command) throws IOException;
}
