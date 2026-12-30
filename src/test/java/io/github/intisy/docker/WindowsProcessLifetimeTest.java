package io.github.intisy.docker;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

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
                .keepsRunning("read -r && exit");
    }

    private static String end(TestProvider provider) {
        return "pkill -f '^dockerd .*/instances/" + provider.getInstanceId() + "/'";
    }

    private static TestProvider ownDaemonProvider(FakeSystem system) {
        TestProvider provider = new TestProvider(system, NOBODY_ANSWERS);
        provider.ownDaemonAnswers = true;
        return provider;
    }

    private static List<String> daemonsOf(FakeSystem system) {
        return system.runningCommands().stream().filter(command -> command.contains("sudo -n dockerd -H")).collect(Collectors.toList());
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
        provider.ownDaemonAnswers = true;

        provider.start();

        String guard = system.runningCommands().stream().filter(command -> command.contains("-u root")).findFirst().get();
        assertEquals("wsl -d Ubuntu -u root -e bash -c trap : HUP INT TERM; read -r && exit; "
                + "for n in 1 2 3 4 5 6 7 8 9 10; do " + end(provider) + " && break; sleep 1; done", guard);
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
        provider.ownDaemonAnswers = true;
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
        provider.ownDaemonAnswers = !forwarder;
        provider.start();

        Thread.currentThread().interrupt();
        provider.stop();

        assertTrue(Thread.interrupted());
        assertEquals(Collections.emptyList(), system.commandsCutShort());
        assertNothingRuns(system);
    }

    @Test
    @DisplayName("a second program that draws the same port takes another one, and its stop leaves the first daemon alone")
    void samePortTwice() throws Exception {
        FakeSystem system = ownDaemon();
        provider = ownDaemonProvider(system);
        provider.start();
        TestProvider second = ownDaemonProvider(system);
        second.takenPorts.add(2500);
        second.start();

        assertEquals("tcp://localhost:2500", provider.getDockerHost());
        assertEquals("tcp://localhost:2501", second.getDockerHost());
        assertEquals(2, daemonsOf(system).size());
        second.stop();

        assertEquals(1, daemonsOf(system).size());
        assertTrue(daemonsOf(system).get(0).contains(provider.getInstanceId()));
    }

    @Test
    @DisplayName("a second program that loses the race for a port ends only its own daemon and tries another port")
    void lostRaceForPort() throws Exception {
        FakeSystem system = ownDaemon();
        provider = ownDaemonProvider(system);
        provider.start();
        TestProvider second = new TestProvider(system, NOBODY_ANSWERS) {
            @Override
            boolean isFreeOnWindows(int port) {
                return true;
            }
        };
        second.ownDaemonAnswers = true;
        second.takenPorts.add(2500);
        second.foreignInfo = "{\"DockerRootDir\":\"/home/alice/.docker-java/instances/" + provider.getInstanceId() + "/data\"}";

        second.start();

        assertEquals("tcp://localhost:2501", second.getDockerHost());
        assertEquals(2, daemonsOf(system).size());
        assertTrue(daemonsOf(system).get(0).contains(provider.getInstanceId()));
        second.stop();
        assertEquals(1, daemonsOf(system).size());
    }

    @Test
    @DisplayName("a daemon that ends because the port is in use is started again on another port")
    void portInUseInLog() throws Exception {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("sudo -n dockerd --version", 0, "yes")
                .answer("echo $HOME", 0, "/home/alice")
                .answer("cat /tmp/docker-java", 0, "listen tcp 127.0.0.1:2500: bind: address already in use")
                .keepsRunning("dockerd -H tcp://127.0.0.1:2501 ");
        provider = new TestProvider(system, NOBODY_ANSWERS) {
            @Override
            String readInfo(int port) {
                return port == 2501 ? super.readInfo(port) : "";
            }
        };
        provider.ownDaemonAnswers = true;

        provider.start();

        assertEquals("tcp://localhost:2501", provider.getDockerHost());
    }

    @Test
    @DisplayName("a port that something in WSL listens on is not taken")
    void portTakenInWsl() throws Exception {
        FakeSystem system = ownDaemon().answer("ss -tlnH", 0, "LISTEN 0 4096 127.0.0.1:2500 0.0.0.0:*\nLISTEN 0 1 *:2501 *:*");
        provider = ownDaemonProvider(system);

        provider.start();

        assertEquals("tcp://localhost:2502", provider.getDockerHost());
    }

    @Test
    @DisplayName("the last port is followed by the first, and 2375 is left to the forwarder")
    void portsWrapAround() throws Exception {
        FakeSystem system = ownDaemon();
        provider = ownDaemonProvider(system);
        provider.preferredPort = 3374;
        provider.takenPorts.add(3374);

        provider.start();

        assertEquals("tcp://localhost:2376", provider.getDockerHost());
    }

    @Test
    @DisplayName("a second start of a running provider does nothing, so that stop still ends everything")
    void secondStartDoesNothing() throws Exception {
        for (boolean forwarder : new boolean[]{true, false}) {
            FakeSystem system = forwarder ? dockerInWsl() : ownDaemon();
            provider = new TestProvider(system, forwarder ? YES : NOBODY_ANSWERS);
            provider.ownDaemonAnswers = true;
            provider.start();
            String host = provider.getDockerHost();
            List<String> running = system.runningCommands();
            int guards = system.commandsContaining("sleep 1; done").size();

            provider.start();

            assertEquals(guards, system.commandsContaining("sleep 1; done").size());
            assertEquals(running, system.runningCommands());
            assertEquals(host, provider.getDockerHost());
            assertEquals(1, provider.exitHooks.size());
            provider.stop();
            assertNothingRuns(system);
        }
    }

    @Test
    @DisplayName("a daemon that died is cleaned up and started again")
    void startAfterDeath() throws Exception {
        FakeSystem system = ownDaemon();
        provider = ownDaemonProvider(system);
        provider.start();
        system.start("wsl", "-c", "pkill -f '^dockerd '");
        assertEquals(0, daemonsOf(system).size());

        provider.start();

        assertEquals(1, daemonsOf(system).size());
        assertEquals(2, system.runningCommands().size());
        assertEquals(1, provider.exitHooks.size());
        assertEquals(Collections.emptyList(), system.commandsContaining("rm -rf"));
        provider.stop();
        assertEquals(1, system.commandsContaining("rm -rf").size());
    }

    @Test
    @DisplayName("a restart that fails keeps the folder with the images and volumes until stop or the end of the program")
    void failedRestartKeepsFolder() throws Exception {
        FakeSystem system = ownDaemon();
        provider = ownDaemonProvider(system);
        provider.start();
        system.start("wsl", "-c", "pkill -f '^dockerd '");
        system.failsToStart("sudo -n dockerd -H");

        assertThrows(IOException.class, () -> provider.start());

        assertNothingRuns(system);
        assertEquals(Collections.emptyList(), system.commandsContaining("rm -rf"));
        assertEquals(1, provider.exitHooks.size());
        provider.exitHooks.get(0).run();
        assertEquals(1, system.commandsContaining("rm -rf").size());
    }

    @Test
    @DisplayName("a restart that then uses the Docker of WSL still lets stop remove the folder")
    void restartOnInstalledDocker() throws Exception {
        FakeSystem system = dockerInWsl().answer("sudo -n dockerd --version", 0, "yes")
                .answer("echo $HOME", 0, "/home/alice").keepsRunning("sudo -n dockerd -H").keepsRunning("read -r && exit");
        boolean[] agreed = {false};
        provider = new TestProvider(system, new SetupConsent(question -> agreed[0] ? "y" : null));
        provider.ownDaemonAnswers = true;
        provider.start();
        system.start("wsl", "-c", "pkill -f '^dockerd '");
        agreed[0] = true;
        provider.start();
        assertEquals("tcp://localhost:2375", provider.getDockerHost());

        provider.stop();

        assertNothingRuns(system);
        assertEquals(1, system.commandsContaining("rm -rf").size());
    }

    @Test
    @DisplayName("the guard is not dismissed while the daemon still runs")
    void guardOutlivesStubbornDaemon() throws Exception {
        FakeSystem system = ownDaemon().daemonsNeverEnd();
        provider = ownDaemonProvider(system);
        provider.start();

        provider.stop();

        assertEquals("", system.inputOf("read -r && exit"));
    }

    @ParameterizedTest
    @CsvSource({"/home/a/.docker-java/instances/12345678, true", "/home/a/.docker-java/instances/87654321, false",
            "/home/a/.docker-java/instances, false", "/home/a, false", "/, false", "home/instances/12345678, false",
            "/home/../instances/12345678, false", "/home/a/x12345678, false"})
    @DisplayName("only the folder of this instance is one to remove")
    void isInstanceDirectory(String directory, boolean expected) {
        assertEquals(expected, WindowsDockerProvider.isInstanceDirectory(directory, "12345678"));
    }

    @Test
    @DisplayName("stop ends its own forwarder and no other")
    void stopEndsOwnForwarderOnly() throws Exception {
        FakeSystem system = dockerInWsl();
        provider = new TestProvider(system, YES);
        provider.start();
        int before = system.commandsContaining("pkill").size();

        provider.stop();

        assertNothingRuns(system);
        assertEquals(before, system.commandsContaining("pkill").size());
    }

    @Test
    @DisplayName("two providers of one program share the forwarder until the last one stops")
    void forwarderIsShared() throws Exception {
        FakeSystem system = dockerInWsl();
        provider = new TestProvider(system, YES);
        provider.start();
        TestProvider second = new TestProvider(system, YES);
        second.start();

        second.stop();
        second.stop();
        assertEquals(1, system.runningCommands().size());

        provider.stop();
        assertNothingRuns(system);
    }

    @Test
    @DisplayName("a port of Windows is free when nothing listens on it")
    void freePort() throws Exception {
        WindowsDockerProvider real = new WindowsDockerProvider(ownDaemon(), NOBODY_ANSWERS);
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
            assertFalse(real.isFreeOnWindows(port));
            assertEquals(port, socket.getLocalPort());
        }
        assertTrue(real.isFreeOnWindows(port));
        assertEquals("", real.readInfo(port));
    }

    @Test
    @DisplayName("the daemon on a port is asked who it is")
    void infoOfDaemon() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/info", exchange -> {
            byte[] answer = "{\"DockerRootDir\":\"/a\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        try {
            assertEquals("{\"DockerRootDir\":\"/a\"}", new WindowsDockerProvider(ownDaemon(), NOBODY_ANSWERS).readInfo(server.getAddress().getPort()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("a daemon that ignores the signal loses its connection into WSL")
    void daemonIgnoresSignal() throws Exception {
        FakeSystem system = ownDaemon().daemonsIgnoreSignals();
        provider = ownDaemonProvider(system);
        provider.start();

        provider.stop();

        assertNothingRuns(system);
    }

    @Test
    @DisplayName("after a restart the client is a new one, since the port can be another")
    void restartGivesNewClient() throws Exception {
        provider = ownDaemonProvider(ownDaemon());
        provider.start();
        DockerClient before = provider.getClient();
        provider.stop();
        provider.start();

        assertNotSame(before, provider.getClient());
    }

    @Test
    @DisplayName("stop signals the daemon once, dismisses the guard and removes exactly the folder of the instance as root")
    void stopRemovesInstanceFolder() throws Exception {
        FakeSystem system = ownDaemon();
        provider = ownDaemonProvider(system);
        provider.start();
        int before = system.rootCommands().size();
        String id = provider.getInstanceId();

        provider.stop();

        List<String> asRoot = system.rootCommands().subList(before, system.rootCommands().size());
        assertEquals(2, asRoot.size());
        assertEquals(1, asRoot.stream().filter(command -> command.contains(end(provider))).count());
        assertTrue(asRoot.get(1).contains(" pgrep -f '^dockerd .*/instances/" + id + "/' "), asRoot.get(1));
        assertTrue(asRoot.get(1).endsWith("rm -rf --one-file-system -- '/home/alice/.docker-java/instances/" + id
                + "' /tmp/docker-java-" + id + ".log"), asRoot.get(1));
        assertFalse(asRoot.get(1).contains("\""), "Java on Windows does not pass double quotes on");
        assertFalse(asRoot.get(1).contains("umount -l"), "a lazy umount hides a mount that still exists");
        assertEquals(1, system.commandsContaining("rm -rf").size());
        assertEquals("\n", system.inputOf("read -r && exit"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"home/alice", "/home/../etc", ""})
    @DisplayName("a folder that is not below an absolute home is not removed as root")
    void strangeHomeIsNotRemoved(String home) throws Exception {
        FakeSystem system = ownDaemon().answer("echo $HOME", 0, home).answer("whoami", 0, "../alice");
        provider = ownDaemonProvider(system);
        provider.start();

        provider.stop();

        assertEquals(Collections.emptyList(), system.commandsContaining("rm -rf"));
    }

    @Test
    @DisplayName("without the right to start dockerd no folder is made")
    void refusedStartLeavesNoFolder() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu();

        assertThrows(RuntimeException.class, () -> new TestProvider(system, NOBODY_ANSWERS).start());

        assertEquals(Collections.emptyList(), system.commandsContaining("mkdir"));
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
