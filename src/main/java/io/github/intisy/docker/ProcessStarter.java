package io.github.intisy.docker;

import java.io.IOException;

/**
 * Starts a native command with stderr merged into stdout. Every command that can change the
 * system goes through it, so a test can answer for the system instead.
 *
 * @author Finn Birich
 */
interface ProcessStarter {

    ProcessStarter SYSTEM = command -> new ProcessBuilder(command).redirectErrorStream(true).start();

    Process start(String... command) throws IOException;
}
