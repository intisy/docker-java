package io.github.intisy.docker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

/**
 * No daemon of the library beside the Docker that runs in the distribution.
 */
@Tag("unit")
public class WslRunningDockerTest {

    private static final String LIST = "pgrep -a -x dockerd; echo";
    private static final String SERVICE = "311 /usr/bin/dockerd -H fd:// --containerd=/run/containerd/containerd.sock\nstatus 0";
    private static final String OWN = "722 dockerd -H tcp://127.0.0.1:2400 --data-root /home/alice/my app/instances/aaaaaaaa/data --exec-root x\nstatus 0";
    private static final SetupConsent YES = new SetupConsent(question -> "y");
    private static final SetupConsent NOBODY_ANSWERS = new SetupConsent(question -> null);

    @RegisterExtension
    final SetupSettings settings = new SetupSettings();

    private TestProvider provider;

    @AfterEach
    void stop() {
        if (provider != null) {
            provider.stop();
        }
    }

    private static FakeSystem system(String running) {
        return FakeSystem.windowsUserWithUbuntu()
                .answer("sudo -n dockerd --version", 0, "yes")
                .answer("echo $HOME", 0, "/home/alice")
                .answer("command -v socat", 0, "/usr/bin/socat")
                .answer(LIST, 0, running)
                .keepsRunning("TCP-LISTEN")
                .keepsRunning("sudo -n dockerd -H")
                .keepsRunning("read -r && exit");
    }

    private TestProvider provider(FakeSystem system, SetupConsent consent) {
        provider = new TestProvider(system, consent);
        provider.ownDaemonAnswers = true;
        return provider;
    }

    private static void assertNoOwnDaemon(FakeSystem system) {
        assertEquals(Collections.emptyList(), system.commandsContaining("sudo -n dockerd -H"));
        assertEquals(Collections.emptyList(), system.commandsContaining("mkdir"));
        assertEquals(Collections.emptyList(), system.runningCommands());
    }

    private String failureOf(FakeSystem system, SetupConsent consent) {
        String message = assertThrows(RuntimeException.class, () -> provider(system, consent).start()).getMessage();
        assertNoOwnDaemon(system);
        return message;
    }

    @ParameterizedTest
    @ValueSource(strings = {SERVICE, "9 dockerd\nstatus 0", OWN + "\n" + SERVICE, "status 3", "", "status 0",
            "ActiveState=activating\nstatus 1", "Job=57\nActiveState=inactive\nstatus 1", "unknown\nstatus 1", "ActiveState=inactive"})
    @DisplayName("without consent no daemon starts beside a running Docker, or one that may run, and the error names the setting")
    void refusesWithoutConsent(String running) {
        FakeSystem system = system(running);

        String message = failureOf(system, NOBODY_ANSWERS);

        assertTrue(message.contains("Set -Ddocker.allow.system.changes=true"), message);
        assertTrue(message.contains("network"), message);
        assertEquals(Collections.emptyList(), system.rootCommands());
    }

    @ParameterizedTest
    @ValueSource(strings = {"status 1", OWN, "ActiveState=inactive\nstatus 1", "Job=0\nActiveState=failed\nstatus 1",
            "ActiveState=inactive\n" + OWN})
    @DisplayName("a stopped Docker, or daemons of the library only, do not keep the own daemon from starting")
    void startsBesideStoppedDocker(String running) throws Exception {
        FakeSystem system = system(running);

        provider(system, NOBODY_ANSWERS).start();

        assertEquals("tcp://localhost:2500", provider.getDockerHost());
        assertEquals(running.endsWith(OWN), system.commandsContaining("sudo -n dockerd -H").get(0).contains("--bip="));
    }

    @Test
    @DisplayName("with consent the running Docker is used")
    void usesItWithConsent() throws Exception {
        FakeSystem system = system(SERVICE);

        provider(system, YES).start();

        assertEquals("tcp://localhost:2375", provider.getDockerHost());
        assertEquals(Collections.emptyList(), system.commandsContaining("sudo -n dockerd -H"));
    }

    @Test
    @DisplayName("with consent but without socat the error says how to get it, and not to consent")
    void namesMissingSocat() {
        FakeSystem system = system(SERVICE).answer("command -v socat", 0, "");

        String message = failureOf(system, YES);

        assertTrue(message.contains("socat") && message.contains("package manager"), message);
        assertFalse(message.contains("docker.allow.system.changes"), message);
    }

    @ParameterizedTest
    @CsvSource({"AB:CD, true", "AB:CD, false", "unreadable, true", "unreadable, false"})
    @DisplayName("the running Docker that listens on port 2375 itself is used without a change, with and without consent")
    void usesDockerOnPort(String idBehindSocket, boolean agreed) throws Exception {
        FakeSystem system = system(SERVICE).answer("/var/run/docker.sock ]", 0, idBehindSocket).answer("command -v socat", 0, "");
        provider(system, agreed ? YES : NOBODY_ANSWERS).portTaken = true;
        provider.infoOnForwardedPort = info("AB:CD");

        String log = logOf(() -> provider.start());

        assertEquals("tcp://localhost:2375", provider.getDockerHost());
        assertEquals(1, Arrays.stream(log.split("\\R")).filter(line -> line.contains("my-pc") && line.contains("/var/lib/docker")).count(), log);
        provider.start();
        provider.stop();
        assertNoOwnDaemon(system);
        assertEquals(Collections.emptyList(), system.rootCommands());
    }

    private static String info(String id) {
        return "{\"ID\":\"" + id + "\",\"RegistryConfig\":{\"IndexConfigs\":{\"docker.io\":{\"Name\":\"docker.io\"}}},\"DockerRootDir\":\"/var/lib/docker\",\"Name\":\"my-pc\",\"ServerVersion\":\"29.0\"}";
    }

    @ParameterizedTest
    @CsvSource({"'', AB:CD", "<html>, AB:CD", "'{\"ID\":null}', AB:CD", "'{\"ID\":\"AB:CD\"}', AB:CD", "docker, EF:GH", "docker, ''"})
    @DisplayName("with consent but with port 2375 taken by no Docker, or by another one, the error says so")
    void namesTakenPort(String answer, String idBehindSocket) {
        FakeSystem system = system(SERVICE).answer("/var/run/docker.sock ]", 0, idBehindSocket);
        provider(system, YES).portTaken = true;
        provider.infoOnForwardedPort = answer.equals("docker") ? info("AB:CD") : answer;

        String message = assertThrows(RuntimeException.class, provider::start).getMessage();

        assertNoOwnDaemon(system);
        assertTrue(message.contains("port 2375 is taken") && message.contains("ss -tlnp"), message);
        assertFalse(message.contains("docker.allow.system.changes"), message);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("without pgrep the error names its package, and not to stop a Docker")
    void namesMissingProcps(boolean agreed) {
        FakeSystem system = system("ActiveState=inactive\nbash: line 1: pgrep: command not found\nstatus 127").answer("command -v socat", 0, "");

        String message = failureOf(system, agreed ? YES : NOBODY_ANSWERS);

        assertTrue(message.contains("procps"), message);
        assertFalse(message.contains("systemctl"), message);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("the error names how to stop that Docker, rootless or not")
    void namesHowToStop(boolean rootless) {
        FakeSystem system = system("9 dockerd\nstatus 0").answer("pgrep -u 0 -x dockerd", 0, rootless ? "rootless" : "");

        String message = failureOf(system, NOBODY_ANSWERS);

        assertEquals(rootless, message.contains("systemctl --user stop docker"), message);
        assertEquals(!rootless, message.contains("-u root -- systemctl stop docker.service docker.socket"), message);
    }

    @Test
    @DisplayName("with consent but without an answer of that Docker the error says so")
    void namesSilentDocker() {
        FakeSystem system = system(SERVICE);
        provider(system, YES).daemonAnswers = false;

        String message = assertThrows(RuntimeException.class, provider::start).getMessage();

        assertNoOwnDaemon(system);
        assertTrue(message.contains("does not answer"), message);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("a stopped Docker that cannot be used is not started, and the own daemon runs instead")
    void leavesStoppedServiceStopped(boolean portTaken) throws Exception {
        FakeSystem system = system("status 1");
        if (!portTaken) {
            system.answer("command -v socat", 0, "");
        }
        provider(system, YES).portTaken = portTaken;

        provider.start();

        assertEquals("tcp://localhost:2500", provider.getDockerHost());
        assertEquals(Collections.emptyList(), system.commandsContaining("service docker start"));
    }

    @Test
    @DisplayName("one warning tells that containers of another Docker on the shared network can lose it")
    void warnsAboutSharedNetwork() {
        assertEquals(1, networkWarnings(system("status 1").answer("/sys/class/net/docker0", 0, "yes"), NOBODY_ANSWERS));
        assertEquals(0, networkWarnings(system("status 1"), NOBODY_ANSWERS));
        assertEquals(0, networkWarnings(system(SERVICE).answer("/sys/class/net/docker0", 0, "yes"), YES));
    }

    private long networkWarnings(FakeSystem system, SetupConsent consent) {
        String log = logOf(() -> provider(system, consent).start());
        provider.stop();
        return Arrays.stream(log.split("\\R")).filter(line -> line.contains("WARN") && line.contains("docker0")).count();
    }

    private static String logOf(Executable action) {
        PrintStream original = System.err;
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        System.setErr(new PrintStream(log, true));
        try {
            assertDoesNotThrow(action);
        } finally {
            System.setErr(original);
        }
        return log.toString();
    }
}
