package io.github.intisy.docker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.stream.Collectors;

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
    @ValueSource(strings = {SERVICE, "9 dockerd\nstatus 0", OWN + "\n" + SERVICE, "status 127", "status 3", ""})
    @DisplayName("without consent no daemon starts beside a running Docker, or one that may run, and the error names the setting")
    void refusesWithoutConsent(String running) {
        FakeSystem system = system(running);

        String message = failureOf(system, NOBODY_ANSWERS);

        assertTrue(message.contains("Set -Ddocker.allow.system.changes=true"), message);
        assertTrue(message.contains("network"), message);
        assertEquals(Collections.emptyList(), system.rootCommands());
    }

    @ParameterizedTest
    @ValueSource(strings = {"status 1", OWN})
    @DisplayName("a stopped Docker, or daemons of the library only, do not keep the own daemon from starting")
    void startsBesideStoppedDocker(String running) throws Exception {
        FakeSystem system = system(running);

        provider(system, NOBODY_ANSWERS).start();

        assertEquals("tcp://localhost:2500", provider.getDockerHost());
        assertEquals(running.equals(OWN), system.commandsContaining("sudo -n dockerd -H").get(0).contains("--bip="));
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

    @Test
    @DisplayName("with consent but with port 2375 taken the error says so")
    void namesTakenPort() {
        FakeSystem system = system(SERVICE);
        provider(system, YES).portTaken = true;

        String message = assertThrows(RuntimeException.class, provider::start).getMessage();

        assertNoOwnDaemon(system);
        assertTrue(message.contains("port 2375 is taken") && message.contains("ss -tlnp"), message);
        assertFalse(message.contains("docker.allow.system.changes"), message);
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
        PrintStream original = System.err;
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        System.setErr(new PrintStream(log, true));
        try {
            provider(system, consent).start();
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            System.setErr(original);
            provider.stop();
        }
        return Arrays.stream(log.toString().split("\\R")).filter(line -> line.contains("WARN") && line.contains("docker0"))
                .collect(Collectors.toList()).size();
    }
}
