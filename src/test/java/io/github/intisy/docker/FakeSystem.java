package io.github.intisy.docker;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Answers commands from a script and records them, so that no test starts a real process.
 * A command nobody scripted succeeds with empty output.
 */
final class FakeSystem implements ProcessStarter {

    private static final class Answer {
        final int exitCode;
        final byte[] output;

        Answer(int exitCode, byte[] output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private final Map<String, Answer> answers = new LinkedHashMap<>();
    private final Map<String, Deque<String>> turns = new LinkedHashMap<>();
    private final List<String> longRunning = new ArrayList<>();
    private final List<String> commands = new ArrayList<>();
    private final Map<String, Process> started = new LinkedHashMap<>();

    static FakeSystem windowsUserWithUbuntu() {
        return new FakeSystem()
                .answer("net session", 2, "")
                .answer("wsl -l -v", 0, "  NAME STATE VERSION\n* Ubuntu Running 2\n", StandardCharsets.UTF_16LE)
                .answer("command -v dockerd", 0, "/usr/bin/dockerd")
                .answer("whoami", 0, "alice")
                .answer("test -S /var/run/docker.sock", 0, "yes")
                .answer("sudo -n dockerd --version", 0, "no")
                .answer("sudo -n true", 0, "no");
    }

    FakeSystem answer(String fragment, int exitCode, String output) {
        return answer(fragment, exitCode, output, Charset.defaultCharset());
    }

    private FakeSystem answer(String fragment, int exitCode, String output, Charset charset) {
        answers.put(fragment, new Answer(exitCode, output.getBytes(charset)));
        return this;
    }

    /** Gives each answer once and repeats the last one. */
    FakeSystem answersInTurn(String fragment, String... outputs) {
        turns.put(fragment, new ArrayDeque<>(Arrays.asList(outputs)));
        return this;
    }

    /** Makes the command run until it is destroyed. */
    FakeSystem keepsRunning(String fragment) {
        longRunning.add(fragment);
        return this;
    }

    private String nextTurn(Deque<String> outputs) {
        return outputs.size() > 1 ? outputs.poll() : outputs.peek();
    }

    List<String> commandsContaining(String fragment) {
        return commands.stream().filter(command -> command.contains(fragment)).collect(Collectors.toList());
    }

    List<String> runningCommands() {
        return started.entrySet().stream().filter(entry -> entry.getValue().isAlive())
                .map(Map.Entry::getKey).collect(Collectors.toList());
    }

    List<String> rootCommands() {
        return commandsContaining("-u root");
    }

    @Override
    public Process start(String... command) {
        String line = String.join(" ", command);
        commands.add(line);
        turns.forEach((fragment, outputs) -> {
            if (line.contains(fragment)) {
                answer(fragment, 0, nextTurn(outputs));
            }
        });
        Answer answer = answers.entrySet().stream()
                .filter(entry -> line.contains(entry.getKey()))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(new Answer(0, new byte[0]));
        Process process = new FakeProcess(answer, longRunning.stream().anyMatch(line::contains));
        started.put(line, process);
        return process;
    }

    private static final class FakeProcess extends Process {
        private final Answer answer;

        private boolean running;

        FakeProcess(Answer answer, boolean running) {
            this.answer = answer;
            this.running = running;
        }

        @Override
        public OutputStream getOutputStream() {
            return new ByteArrayOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(answer.output);
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public int waitFor() {
            return answer.exitCode;
        }

        @Override
        public int exitValue() {
            return answer.exitCode;
        }

        @Override
        public void destroy() {
            running = false;
        }

        @Override
        public boolean isAlive() {
            return running;
        }
    }
}
