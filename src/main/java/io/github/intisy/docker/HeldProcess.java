package io.github.intisy.docker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * A command whose life is tied to this program: it has to end once its standard input closes, which
 * {@link #end()} does and the operating system does when this program is gone, however it ended.
 * Its output is read all the time, so that it never waits for a full pipe.
 *
 * @author Finn Birich
 */
final class HeldProcess {
    private static final Logger log = LoggerFactory.getLogger(HeldProcess.class);
    private static final int KEPT_CHARACTERS = 8192;
    /** Longer than the 15 seconds that dockerd gives its containers. */
    private static final int SECONDS_TO_END = 20;

    private final Process process;
    private final StringBuilder latestOutput = new StringBuilder();

    private HeldProcess(Process process) {
        this.process = process;
    }

    static HeldProcess start(ProcessStarter processes, String... command) throws IOException {
        HeldProcess held = new HeldProcess(processes.start(command));
        Thread reader = new Thread(held::readOutput, "docker-java-output");
        reader.setDaemon(true);
        reader.start();
        return held;
    }

    private void readOutput() {
        char[] buffer = new char[1024];
        try (BufferedReader output = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (int length; (length = output.read(buffer)) >= 0; ) {
                keep(buffer, length);
            }
        } catch (IOException e) {
            log.debug("Output of the held process ended: {}", e.getMessage());
        }
    }

    private synchronized void keep(char[] text, int length) {
        latestOutput.append(text, 0, length);
        latestOutput.delete(0, Math.max(0, latestOutput.length() - KEPT_CHARACTERS));
    }

    synchronized String latestOutput() {
        return latestOutput.toString().trim();
    }

    boolean isAlive() {
        return process.isAlive();
    }

    /**
     * Ends the command after telling it, with a line on its input, that there is nothing left to do.
     */
    void dismiss() {
        try {
            process.getOutputStream().write('\n');
        } catch (IOException e) {
            log.debug("The held process was gone already: {}", e.getMessage());
        }
        end();
    }

    /**
     * @return whether the command ended by itself
     */
    boolean end() {
        boolean endedItself = false;
        try {
            process.getOutputStream().close();
        } catch (IOException e) {
            log.debug("Input of the held process was closed already: {}", e.getMessage());
        }
        try {
            endedItself = process.waitFor(SECONDS_TO_END, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        process.destroy();
        return endedItself;
    }
}
