package io.github.intisy.docker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

/**
 * That nothing the library started in WSL outlives a failed start, a stop or the program.
 */
@Tag("unit")
public class WindowsProcessLifetimeTest {

    private static final SetupConsent YES = new SetupConsent(question -> "y");
    private static final SetupConsent NOBODY_ANSWERS = new SetupConsent(question -> null);

    @RegisterExtension
    final SetupSettings settings = new SetupSettings();

    private TestProvider provider;

    @AfterEach
    void stop() {
        Thread.interrupted();
        if (provider != null) {
            provider.stop();
        }
    }

    private static FakeSystem dockerInWsl() {
        return FakeSystem.windowsUserWithUbuntu()
                .answer("command -v socat", 0, "/usr/bin/socat")
                .keepsRunning("TCP-LISTEN");
    }

    private static FakeSystem ownDaemon() {
        return FakeSystem.windowsUserWithUbuntu()
                .answer("sudo -n dockerd --version", 0, "yes")
                .answer("echo $HOME", 0, "/home/alice")
                .keepsRunning("sudo -n dockerd -H")
                .keepsRunning("cat >/dev/null");
    }

    private static void assertNothingRuns(FakeSystem system) {
        assertEquals(Collections.emptyList(), system.runningCommands());
    }

    @Test
    @DisplayName("an interrupt while the forwarder comes up ends the forwarder and the start")
    void interruptEndsForwarder() {
        FakeSystem system = dockerInWsl();
        provider = new TestProvider(system, YES);
        provider.interruptedPause = 2;

        assertThrows(InterruptedException.class, provider::start);

        assertEquals(1, system.commandsContaining("TCP-LISTEN").size());
        assertNothingRuns(system);
        assertEquals(Collections.emptyList(), system.commandsContaining("sudo -n dockerd -H"));
        assertEquals(Collections.emptyList(), provider.exitHooks);
    }

    @Test
    @DisplayName("an unchecked exception while the forwarder comes up ends the forwarder")
    void uncheckedExceptionEndsForwarder() {
        FakeSystem system = dockerInWsl();
        provider = new TestProvider(system, YES) {
            @Override
            boolean testDockerConnection(String host, int port) {
                throw new IllegalStateException("broken");
            }
        };

        assertThrows(IllegalStateException.class, provider::start);

        assertEquals(1, system.commandsContaining("TCP-LISTEN").size());
        assertNothingRuns(system);
    }

    @Test
    @DisplayName("a forwarder that cannot be started is not taken for one that answers")
    void forwarderThatCannotStartIsNotUsed() {
        FakeSystem system = dockerInWsl().failsToStart("TCP-LISTEN").answer("sudo -n dockerd --version", 0, "yes");
        provider = new TestProvider(system, YES);

        assertThrows(RuntimeException.class, provider::start);

        assertNotEquals("tcp://localhost:2375", provider.getDockerHost());
        assertEquals(1, system.commandsContaining("sudo -n dockerd -H").size());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    @DisplayName("an interrupt while the own daemon comes up ends the daemon")
    void interruptEndsOwnDaemon(int pause) {
        FakeSystem system = ownDaemon();
        provider = new TestProvider(system, NOBODY_ANSWERS);
        provider.interruptedPause = pause;

        assertThrows(InterruptedException.class, provider::start);

        assertEquals(1, system.commandsContaining("sudo -n dockerd -H").size());
        assertNothingRuns(system);
        assertEquals(Collections.emptyList(), provider.exitHooks);
    }

    @Test
    @DisplayName("an own daemon that Windows does not reach is ended")
    void unreachedOwnDaemonIsEnded() {
        FakeSystem system = ownDaemon();
        provider = new TestProvider(system, NOBODY_ANSWERS);

        assertThrows(RuntimeException.class, provider::start);

        assertNothingRuns(system);
    }

    @Test
    @DisplayName("the forwarder ends with the input that the program holds open")
    void forwarderEndsWithItsInput() throws Exception {
        FakeSystem system = dockerInWsl();
        provider = new TestProvider(system, YES);
        provider.start();
        assertEquals(1, system.runningCommands().size());

        system.programDies();

        assertNothingRuns(system);
    }

    @Test
    @DisplayName("the own daemon has a guard as root that ends it with the input that the program holds open")
    void ownDaemonHasGuard() throws Exception {
        FakeSystem system = ownDaemon();
        provider = new TestProvider(system, NOBODY_ANSWERS);
        provider.portTaken = true;

        provider.start();

        String port = provider.getDockerHost().replaceAll(".*:", "");
        assertEquals(1, system.runningCommands().stream().filter(command -> command.contains("-u root")
                && command.contains("cat >/dev/null") && command.contains("pkill -f 'dockerd.*127.0.0.1[:]" + port + "'")).count());
        provider.stop();
        assertNothingRuns(system);
    }

    @Test
    @DisplayName("a program that ends without stop ends the forwarder, and stop takes the hook back")
    void exitHookEndsForwarder() throws Exception {
        FakeSystem system = dockerInWsl();
        provider = new TestProvider(system, YES);
        provider.start();
        assertEquals(1, provider.exitHooks.size());

        provider.exitHooks.get(0).run();

        assertNothingRuns(system);
        assertEquals(Collections.emptyList(), provider.exitHooks);
    }

    @Test
    @DisplayName("a program that ends without stop ends the own daemon")
    void exitHookEndsOwnDaemon() throws Exception {
        FakeSystem system = ownDaemon();
        provider = new TestProvider(system, NOBODY_ANSWERS);
        provider.portTaken = true;
        provider.start();
        assertEquals(1, provider.exitHooks.size());

        provider.exitHooks.get(0).run();

        assertNothingRuns(system);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("stop on an interrupted thread still lets every command finish, and keeps the interrupt")
    void stopWorksWhenInterrupted(boolean forwarder) throws Exception {
        FakeSystem system = forwarder ? dockerInWsl() : ownDaemon();
        provider = new TestProvider(system, forwarder ? YES : NOBODY_ANSWERS);
        provider.portTaken = !forwarder;
        provider.start();

        Thread.currentThread().interrupt();
        provider.stop();

        assertTrue(Thread.interrupted());
        assertEquals(Collections.emptyList(), system.commandsCutShort());
        assertNothingRuns(system);
    }

    @Test
    @DisplayName("what the held process writes is read, so that it never waits for a full pipe")
    void heldOutputIsDrained() throws Exception {
        FakeSystem system = dockerInWsl().answer("TCP-LISTEN", 0, String.join("", Collections.nCopies(100000, "x")));
        provider = new TestProvider(system, YES);

        provider.start();

        long deadline = System.currentTimeMillis() + 5000;
        while (system.unreadOutputOf("TCP-LISTEN") > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(0, system.unreadOutputOf("TCP-LISTEN"));
    }
}
