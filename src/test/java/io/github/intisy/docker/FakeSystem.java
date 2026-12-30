package io.github.intisy.docker;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

    private boolean daemonsIgnoreSignals;
    private boolean daemonsNeverEnd;
    private final Map<String, Answer> answers = new LinkedHashMap<>();
    private final Map<String, Deque<String>> turns = new LinkedHashMap<>();
    private final List<String> longRunning = new ArrayList<>();
    private final List<String> commands = new ArrayList<>();
    private final List<String> unstartable = new ArrayList<>();
    private final List<FakeProcess> started = new ArrayList<>();

    static FakeSystem windowsUserWithUbuntu() {
        return new FakeSystem()
                .answer("net session", 2, "")
                .answer("wsl -l -v", 0, "  NAME STATE VERSION\n* Ubuntu Running 2\n", StandardCharsets.UTF_16LE)
                .answer("command -v dockerd", 0, "/usr/bin/dockerd")
                .answer("whoami", 0, "alice")
                .answer("pgrep -a -x dockerd; echo", 0, "status 1")
                .answer("sudo -n dockerd --version", 0, "no")
                .answer("sudo -n true", 0, "no");
    }

    FakeSystem answer(String fragment, int exitCode, String output) {
        return answer(fragment, exitCode, output, StandardCharsets.UTF_8);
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

    FakeSystem failsToStart(String fragment) {
        unstartable.add(fragment);
        return this;
    }

    /** Makes the command run until its input is closed or it is destroyed. */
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
        return started.stream().filter(Process::isAlive).map(process -> process.line).collect(Collectors.toList());
    }

    /** Closes what the program held open, as Windows does when the program is gone. */
    void programDies() {
        started.forEach(process -> process.running = false);
    }

    List<String> commandsCutShort() {
        return started.stream().filter(process -> process.cutShort).map(process -> process.line).collect(Collectors.toList());
    }

    int unreadOutputOf(String fragment) {
        return started.stream().filter(process -> process.line.contains(fragment))
                .mapToInt(process -> process.output.available()).sum();
    }

    List<String> rootCommands() {
        return commandsContaining("-u root");
    }

    @Override
    public Process start(String... command) throws IOException {
        String line = String.join(" ", command);
        commands.add(line);
        if (unstartable.stream().anyMatch(line::contains)) {
            throw new IOException("cannot start " + line);
        }
        killMatchingDaemons(line);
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
        FakeProcess process = new FakeProcess(line, answer, longRunning.stream().anyMatch(line::contains));
        started.add(process);
        return process;
    }

    FakeSystem daemonsIgnoreSignals() {
        daemonsIgnoreSignals = true;
        return this;
    }

    /** Makes a dockerd outlive its signals, its closed input and the wait for it. */
    FakeSystem daemonsNeverEnd() {
        daemonsNeverEnd = true;
        return daemonsIgnoreSignals();
    }

    /** Does what {@code pkill -f} does in WSL to the dockerd behind a command that still runs. */
    private void killMatchingDaemons(String line) {
        Matcher pkill = Pattern.compile("-c (?!trap).*pkill -f '([^']*)'").matcher(line);
        if (pkill.find() && !daemonsIgnoreSignals) {
            started.stream().filter(process -> Pattern.compile(pkill.group(1)).matcher(process.dockerdCommandLine()).find())
                    .forEach(process -> process.running = false);
        }
    }

    String inputOf(String fragment) {
        return started.stream().filter(process -> process.line.contains(fragment))
                .map(process -> process.input.toString()).collect(Collectors.joining());
    }

    private final class FakeProcess extends Process {
        private final String line;
        private final Answer answer;
        private final ByteArrayInputStream output;

        private final ByteArrayOutputStream input = new ByteArrayOutputStream() {
            @Override
            public void close() {
                running = false;
            }
        };
        private boolean running;
        private boolean cutShort;

        FakeProcess(String line, Answer answer, boolean running) {
            this.line = line;
            this.answer = answer;
            this.output = new ByteArrayInputStream(answer.output);
            this.running = running;
        }

        String dockerdCommandLine() {
            int start = line.indexOf("dockerd -H");
            return start < 0 ? "" : line.substring(start).replace("'", "");
        }

        @Override
        public OutputStream getOutputStream() {
            return input;
        }

        @Override
        public InputStream getInputStream() {
            return output;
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
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            if (Thread.interrupted()) {
                cutShort = true;
                throw new InterruptedException();
            }
            return !(daemonsNeverEnd && line.contains("sudo -n dockerd -H"));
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
