package io.github.intisy.docker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the Windows setup does to the system with and without consent, against {@link FakeSystem}.
 */
@Tag("unit")
public class WindowsSetupConsentTest {

    private static final String AS_ROOT = "wsl -d Ubuntu -u root -e bash -c ";
    private static final String WRITE_DOCKERD_RULE = AS_ROOT
            + "if [ -e /etc/sudoers.d/dockerd ] && ! echo 'alice ALL=(ALL) NOPASSWD: /usr/bin/dockerd' | cmp -s - /etc/sudoers.d/dockerd; "
            + "then echo foreign; "
            + "else echo 'alice ALL=(ALL) NOPASSWD: /usr/bin/dockerd' > /etc/sudoers.d/dockerd && chmod 440 /etc/sudoers.d/dockerd; fi";
    private static final String END_FORWARDER = AS_ROOT + "pkill -9 -f 'socat.*[:]2375'";
    private static final String OPEN_FORWARDER = AS_ROOT
            + "exec socat TCP-LISTEN:2375,bind=127.0.0.1,reuseaddr,fork UNIX-CONNECT:/var/run/docker.sock "
            + "</dev/null >/tmp/socat-2375.log 2>&1";
    private static final String START_SERVICE = AS_ROOT + "service docker start 2>&1";
    private static final String INSTALL_SOCAT = AS_ROOT + "apt-get update -qq && apt-get install -y -qq socat 2>&1";

    private static final SetupConsent NOBODY_ANSWERS = new SetupConsent(question -> null);
    private static final SetupConsent YES = new SetupConsent(question -> "y");

    @RegisterExtension
    final SetupSettings settings = new SetupSettings();

    private final List<String> questions = new ArrayList<>();
    private TestProvider attached;

    @AfterEach
    void detach() {
        DockerProvider.resetBaseDirectory();
        if (attached != null) {
            attached.stop();
        }
    }

    /** Answers for the network and skips the waiting. */
    private static final class TestProvider extends WindowsDockerProvider {
        private boolean portTaken;
        private boolean daemonAnswers = true;
        private final List<String> triedHosts = new ArrayList<>();

        TestProvider(FakeSystem system, SetupConsent consent) {
            super(system, consent);
        }

        @Override
        void pause(long milliseconds) {
        }

        @Override
        boolean isPortOpen(String host, int port) {
            triedHosts.add(host);
            return portTaken;
        }

        @Override
        long daemonTimeoutMillis() {
            return 50;
        }

        @Override
        boolean testDockerConnection(String host, int port) {
            return daemonAnswers && "localhost".equals(host);
        }
    }

    private SetupConsent answering(String fragment, String answer) {
        return new SetupConsent(question -> {
            questions.add(question);
            return question.contains(fragment) ? answer : null;
        });
    }

    private static FakeSystem dockerRunningInWsl() {
        return FakeSystem.windowsUserWithUbuntu()
                .answer("hostname -I", 0, "172.20.0.2")
                .answer("command -v socat", 0, "/usr/bin/socat")
                .keepsRunning("TCP-LISTEN");
    }

    private static RuntimeException startFails(FakeSystem system, SetupConsent consent) {
        return assertThrows(RuntimeException.class, () -> new TestProvider(system, consent).start());
    }

    private static void assertSystemUntouched(FakeSystem system) {
        assertEquals(Collections.emptyList(), system.rootCommands());
        for (String command : system.commandsContaining("sudo ")) {
            assertEquals("wsl -d Ubuntu -e bash -c sudo -n dockerd --version >/dev/null 2>&1 && echo yes || echo no", command);
        }
    }

    @Test
    @DisplayName("without an answer nothing runs as root to reach the Docker already in WSL")
    void noAnswerOpensNoForwarder() {
        FakeSystem system = dockerRunningInWsl();

        startFails(system, NOBODY_ANSWERS);

        assertSystemUntouched(system);
        assertEquals(Collections.emptyList(), system.commandsContaining("TCP-LISTEN"));
    }

    @Test
    @DisplayName("without an answer the Docker service is not started")
    void noAnswerStartsNoService() {
        FakeSystem system = dockerRunningInWsl().answer("test -S /var/run/docker.sock", 0, "no");

        startFails(system, NOBODY_ANSWERS);

        assertSystemUntouched(system);
        assertEquals(Collections.emptyList(), system.commandsContaining("service docker"));
    }

    @Test
    @DisplayName("docker.auto.setup=false keeps an old sudo rule for every command unused")
    void autoSetupFalseTouchesNothing() {
        System.setProperty("docker.auto.setup", "false");
        FakeSystem system = dockerRunningInWsl()
                .answer("test -S /var/run/docker.sock", 0, "no")
                .answer("command -v socat", 0, "");

        startFails(system, YES);

        assertSystemUntouched(system);
    }

    @Test
    @DisplayName("with consent only the forwarder is opened, on the loopback address, and stop ends it")
    void consentOpensForwarder() throws Exception {
        FakeSystem system = dockerRunningInWsl();
        TestProvider provider = attached = new TestProvider(system, answering("port 2375", "y"));

        provider.start();

        assertEquals(Arrays.asList(END_FORWARDER, OPEN_FORWARDER), system.rootCommands());
        assertEquals("tcp://localhost:2375", provider.getDockerHost());
        assertEquals(1, questions.size());
        assertTrue(questions.get(0).contains("127.0.0.1"), questions.get(0));
        assertFalse(questions.get(0).contains("installs"), questions.get(0));
        assertFalse(questions.get(0).contains("starts the Docker service"), questions.get(0));

        provider.stop();
        attached = null;

        assertEquals(Arrays.asList(END_FORWARDER, OPEN_FORWARDER, END_FORWARDER), system.rootCommands());
    }

    @Test
    @DisplayName("the forwarder lives in a WSL process that is held until stop, since WSL ends what a finished one leaves")
    void forwarderIsHeldUntilStop() throws Exception {
        FakeSystem system = dockerRunningInWsl();
        TestProvider provider = attached = new TestProvider(system, YES);

        provider.start();
        assertEquals(Collections.singletonList(OPEN_FORWARDER), system.runningCommands());

        provider.stop();
        attached = null;
        assertEquals(Collections.emptyList(), system.runningCommands());
    }

    @Test
    @DisplayName("a notice of WSL itself is not read as the answer of a command")
    void wslNoticesAreNotOutput() {
        String notice = "wsl: Failed to translate 'C:\\Windows'\n";
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("command -v dockerd", 1, notice)
                .answer("sudo -n dockerd --version", 0, notice + "yes")
                .answer("whoami", 0, notice + "alice");

        RuntimeException failure = startFails(system, NOBODY_ANSWERS);

        assertTrue(failure.getMessage().contains("Docker is not installed in WSL"), failure.getMessage());

        system.answer("command -v dockerd", 0, notice + "/usr/bin/dockerd");

        failure = startFails(system, NOBODY_ANSWERS);

        assertTrue(failure.getMessage().contains("dockerd failed to start"), failure.getMessage());
        assertSystemUntouchedButForDaemon(system);
    }

    private static void assertSystemUntouchedButForDaemon(FakeSystem system) {
        assertEquals(Collections.emptyList(), system.rootCommands());
        assertEquals(1, system.commandsContaining("sudo -n dockerd -H").size());
    }

    @Test
    @DisplayName("after stop the next start asks and connects again")
    void stopForgetsTheForwarder() throws Exception {
        TestProvider first = attached = new TestProvider(dockerRunningInWsl(), YES);
        first.start();
        first.stop();
        attached = null;
        FakeSystem system = dockerRunningInWsl();

        startFails(system, NOBODY_ANSWERS);

        assertSystemUntouched(system);
    }

    @Test
    @DisplayName("the question names every step: service, socat and port")
    void oneQuestionNamesEveryStep() throws Exception {
        FakeSystem system = dockerRunningInWsl()
                .answersInTurn("test -S /var/run/docker.sock", "no", "yes")
                .answersInTurn("command -v socat", "", "/usr/bin/socat");
        TestProvider provider = attached = new TestProvider(system, answering("port 2375", "y"));

        provider.start();

        assertEquals(Arrays.asList(START_SERVICE, INSTALL_SOCAT, END_FORWARDER, OPEN_FORWARDER), system.rootCommands());
        assertEquals(1, questions.size());
        assertTrue(questions.get(0).contains("installs the socat package"), questions.get(0));
        assertTrue(questions.get(0).contains("starts the Docker service"), questions.get(0));
        assertTrue(questions.get(0).contains("as root inside WSL"), questions.get(0));
        assertTrue(questions.get(0).contains("ends a socat forwarder that is already on port 2375"), questions.get(0));
    }

    private static String warningsOf(Runnable action) {
        PrintStream original = System.err;
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        System.setErr(new PrintStream(log, true));
        try {
            action.run();
        } finally {
            System.setErr(original);
        }
        return Arrays.stream(log.toString().split("\\R")).filter(line -> line.contains("WARN")).collect(Collectors.joining("\n"));
    }

    @Test
    @DisplayName("leaving the Docker in WSL aside is a warning that says what is missing and what to set")
    void unusedDockerIsAWarning() {
        String warnings = warningsOf(() -> startFails(dockerRunningInWsl(), NOBODY_ANSWERS));

        assertTrue(warnings.contains("images and containers are not visible"), warnings);
        assertTrue(warnings.contains("-Ddocker.allow.system.changes=true"), warnings);
        assertFalse(warnings.contains("docker.auto.setup"), warnings);
    }

    @Test
    @DisplayName("the warning names docker.auto.setup=false when that forbids it")
    void warningNamesTheForbiddingSetting() {
        System.setProperty("docker.auto.setup", "false");

        String warnings = warningsOf(() -> startFails(dockerRunningInWsl(), YES));

        assertTrue(warnings.contains("-Ddocker.allow.system.changes=true and remove -Ddocker.auto.setup=false"), warnings);
    }

    @Test
    @DisplayName("a program already on port 2375 of Windows is not taken for the daemon in WSL")
    void takenPortIsLeftAlone() {
        FakeSystem system = dockerRunningInWsl();
        TestProvider provider = new TestProvider(system, answering("port 2375", "y"));
        provider.portTaken = true;

        assertThrows(RuntimeException.class, provider::start);

        assertEquals(Collections.singletonList(END_FORWARDER), system.rootCommands());
    }

    @Test
    @DisplayName("a forwarder that Windows does not reach is closed again")
    void unreachableForwarderIsClosed() {
        FakeSystem system = dockerRunningInWsl();
        TestProvider provider = new TestProvider(system, answering("port 2375", "y"));
        provider.daemonAnswers = false;

        assertThrows(RuntimeException.class, provider::start);

        assertEquals(Arrays.asList(END_FORWARDER, OPEN_FORWARDER, END_FORWARDER), system.rootCommands());
    }

    @Test
    @DisplayName("without an answer no sudo rule for dockerd is written, and the error says what to set or run")
    void noAnswerWritesNoDockerdRule() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu();

        RuntimeException failure = startFails(system, NOBODY_ANSWERS);

        assertSystemUntouched(system);
        assertTrue(failure.getMessage().contains("-Ddocker.allow.system.changes=true"), failure.getMessage());
        assertTrue(failure.getMessage().contains("echo \"#$(id -u) ALL=(ALL) NOPASSWD: /usr/bin/dockerd\""
                + " | sudo tee /etc/sudoers.d/docker-java-dockerd"
                + " && sudo chmod 440 /etc/sudoers.d/docker-java-dockerd"), failure.getMessage());
    }

    @Test
    @DisplayName("with consent exactly the rule for dockerd is written, and the question says it amounts to root")
    void consentWritesDockerdRuleOnly() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu();

        startFails(system, answering("sudo rule", "y"));

        assertEquals(Collections.singletonList(WRITE_DOCKERD_RULE), system.rootCommands());
        String question = questions.get(questions.size() - 1);
        assertTrue(question.contains("amounts to root"), question);
    }

    @Test
    @DisplayName("a file for dockerd that somebody else wrote is named and not overwritten")
    void foreignDockerdRuleIsKept() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("cmp -s", 0, "foreign");

        RuntimeException failure = startFails(system, answering("sudo rule", "y"));

        assertEquals(Collections.singletonList(WRITE_DOCKERD_RULE), system.rootCommands());
        assertTrue(failure.getMessage().contains("/etc/sudoers.d/dockerd already exists"), failure.getMessage());
        assertTrue(failure.getMessage().contains("sudo tee /etc/sudoers.d/docker-java-dockerd"), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"a'; id #", "a b", "$(id)", "alice\nroot", "", "ALL",
            "a.b@corp.com", "CORP\\bob", "%wheel", "#0", "-x"})
    @DisplayName("an unsafe user name reaches no root command, and the error gives the manual one")
    void unsafeUserNameWritesNoRule(String name) {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("whoami", 0, name);

        IOException failure = assertThrows(IOException.class, () -> new TestProvider(system, answering("sudo rule", "y")).start());

        assertEquals(Collections.emptyList(), system.rootCommands());
        assertTrue(failure.getMessage().contains("#$(id -u) ALL=(ALL) NOPASSWD: /usr/bin/dockerd"), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"a'; id #", "ALL", "a.b@corp.com", "CORP\\bob"})
    @DisplayName("an unsafe user name stops the Docker installation before it begins")
    void unsafeUserNameInstallsNoDocker(String name) {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("command -v dockerd", 1, "")
                .answer("whoami", 0, name);

        IOException failure = assertThrows(IOException.class, () -> new TestProvider(system, YES).start());

        assertEquals(Collections.emptyList(), system.rootCommands());
        assertTrue(failure.getMessage().contains("sudo usermod -aG docker"), failure.getMessage());
    }

    @Test
    @DisplayName("without an answer Docker is not installed in WSL")
    void noAnswerInstallsNoDocker() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("command -v dockerd", 1, "");

        RuntimeException failure = startFails(system, NOBODY_ANSWERS);

        assertSystemUntouched(system);
        assertTrue(failure.getMessage().contains("-Ddocker.allow.system.changes=true"), failure.getMessage());
        assertTrue(failure.getMessage().contains("https://get.docker.com"), failure.getMessage());
    }

    @Test
    @DisplayName("the question for the Docker installation names root and the group, and yes runs just that")
    void consentInstallsDocker() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("command -v dockerd", 1, "");

        assertThrows(IOException.class, () -> new TestProvider(system, answering("Docker needs to be installed", "y")).start());

        assertEquals(Arrays.asList(AS_ROOT + "curl -fsSL https://get.docker.com | sh 2>&1",
                AS_ROOT + "usermod -aG docker alice"), system.rootCommands());
        assertTrue(questions.get(0).contains("as root inside WSL"), questions.get(0));
        assertTrue(questions.get(0).contains("docker group"), questions.get(0));
    }

    @Test
    @DisplayName("the daemon is started without waiting for a password and with quoted directories")
    void daemonCommandIsQuotedAndNeverAsks() {
        DockerProvider.setWslBaseDirectory("it's; mine");
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("sudo -n dockerd --version", 0, "yes")
                .answer("echo $HOME", 0, "/home/alice");

        startFails(system, NOBODY_ANSWERS);

        assertEquals(1, system.commandsContaining("sudo -n dockerd -H").size());
        String daemon = system.commandsContaining("sudo -n dockerd -H").get(0);
        assertTrue(daemon.contains("--data-root '/home/alice/it'\\''s; mine/instances/"), daemon);
        for (String command : system.commandsContaining("sudo ")) {
            assertEquals(command, command.replaceAll("sudo (?!-n )", "sudo -n "));
        }
        for (String command : system.commandsContaining("mine")) {
            assertFalse(command.replace("it'\\''s; mine", "").contains("mine"), command);
        }
    }

    private static FakeSystem ownDaemonStarts() {
        return FakeSystem.windowsUserWithUbuntu()
                .answer("sudo -n dockerd --version", 0, "yes")
                .answer("echo $HOME", 0, "/home/alice")
                .answer("hostname -I", 0, "172.20.0.2")
                .keepsRunning("sudo -n dockerd -H");
    }

    @Test
    @DisplayName("the library's own daemon in WSL listens on the loopback address only")
    void ownDaemonListensOnLoopback() throws Exception {
        FakeSystem system = ownDaemonStarts();
        TestProvider provider = new TestProvider(system, NOBODY_ANSWERS);
        provider.portTaken = true;

        provider.start();

        String port = provider.getDockerHost().replaceAll(".*:", "");
        assertEquals("tcp://localhost:" + port, provider.getDockerHost());
        assertEquals(1, system.commandsContaining("sudo -n dockerd -H tcp://127.0.0.1:" + port + " ").size());
        assertEquals(Collections.emptyList(), system.commandsContaining("0.0.0.0"));
        provider.stop();
    }

    @Test
    @DisplayName("a daemon Windows cannot reach is ended, and the error names localhostForwarding")
    void unreachableOwnDaemonNamesTheSetting() {
        FakeSystem system = ownDaemonStarts().answer("ss -tlnp", 0, "LISTEN 0 4096 127.0.0.1");
        TestProvider provider = new TestProvider(system, NOBODY_ANSWERS);

        RuntimeException failure = assertThrows(RuntimeException.class, provider::start);

        assertTrue(failure.getMessage().contains("localhostForwarding=true"), failure.getMessage());
        assertTrue(failure.getMessage().contains(".wslconfig"), failure.getMessage());
        assertTrue(failure.getMessage().contains("wsl --shutdown"), failure.getMessage());
        assertEquals(Collections.singleton("localhost"), new java.util.HashSet<>(provider.triedHosts));
        assertEquals(1, system.commandsContaining("sudo -n dockerd -H").size());
        assertEquals(1, system.rootCommands().size());
        assertTrue(system.rootCommands().get(0).contains("pkill -f 'dockerd"), system.rootCommands().get(0));
    }

    @Test
    @DisplayName("a daemon that never listened is not blamed on localhostForwarding")
    void silentOwnDaemonDoesNotNameTheSetting() {
        FakeSystem system = ownDaemonStarts().answer("ss -tlnp", 0, "port not found");

        RuntimeException failure = startFails(system, NOBODY_ANSWERS);

        assertFalse(failure.getMessage().contains("localhostForwarding"), failure.getMessage());
    }

    @Test
    @DisplayName("stop removes the instance directory by its quoted name")
    void stopQuotesTheDirectory() {
        DockerProvider.setWslBaseDirectory("a b; c");
        FakeSystem system = FakeSystem.windowsUserWithUbuntu();
        WindowsDockerProvider provider = inWsl(system, NOBODY_ANSWERS);

        provider.stopWslDaemon();

        assertEquals(Collections.singletonList("wsl -d Ubuntu -e bash -c rm -rf ~/'a b; c/instances/" + provider.getInstanceId() + "'"),
                system.commandsContaining("rm -rf"));
    }

    @Test
    @DisplayName("without an answer Ubuntu is not installed and no elevation prompt opens")
    void noAnswerInstallsNoUbuntu() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("wsl -l -v", 1, "");

        RuntimeException failure = startFails(system, NOBODY_ANSWERS);

        assertEquals(Collections.emptyList(), system.commandsContaining("powershell"));
        assertTrue(failure.getMessage().contains("-Ddocker.allow.system.changes=true"), failure.getMessage());
        assertTrue(failure.getMessage().contains("wsl --install -d Ubuntu"), failure.getMessage());
    }

    @Test
    @DisplayName("without an answer an administrator's process enables no Windows feature")
    void noAnswerEnablesNoFeatureAsAdministrator() {
        FakeSystem system = new FakeSystem().answer("Get-WindowsOptionalFeature", 0, "Disabled");

        RuntimeException failure = assertThrows(RuntimeException.class, () -> WindowsFeatures.ensureEnabled(
                WindowsFeatures.CONTAINERS, null, system, NOBODY_ANSWERS));

        assertEquals(Collections.emptyList(), system.commandsContaining("Enable-WindowsOptionalFeature"));
        assertTrue(failure.getMessage().contains("-Ddocker.allow.system.changes=true"), failure.getMessage());
    }

    @Test
    @DisplayName("without an answer no elevation prompt opens for a Windows feature")
    void noAnswerOpensNoElevationPromptForFeature() {
        FakeSystem system = new FakeSystem().answer("net session", 2, "");

        assertThrows(RuntimeException.class, () -> WindowsFeatures.ensureEnabled(
                WindowsFeatures.HYPER_V, null, system, NOBODY_ANSWERS));

        assertEquals(Collections.emptyList(), system.commandsContaining("RunAs"));
    }

    @Test
    @DisplayName("with consent an administrator's process enables the Windows feature")
    void consentEnablesFeature() throws IOException {
        FakeSystem system = new FakeSystem().answer("Get-WindowsOptionalFeature", 0, "Disabled");

        WindowsFeatures.ensureEnabled(WindowsFeatures.CONTAINERS, null, system, YES);

        assertEquals(1, system.commandsContaining("Enable-WindowsOptionalFeature").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Containers; Remove-Item C:\\", "Containers -All", "$(x)", "", "a'b"})
    @DisplayName("a feature name that is more than a name reaches no PowerShell")
    void unsafeFeatureNameIsRefused(String name) {
        FakeSystem system = new FakeSystem();

        assertThrows(IllegalArgumentException.class, () -> WindowsFeatures.ensureEnabled(name, null, system, YES));

        assertEquals(Collections.emptyList(), system.commandsContaining(""));
        assertThrows(IllegalArgumentException.class, () -> WindowsFeatures.isEnabled(name, system));
    }

    @Test
    @DisplayName("without an answer the NVIDIA toolkit is not installed")
    void noAnswerInstallsNoToolkit() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("nvidia-smi", 0, "RTX");

        IOException failure = assertThrows(IOException.class,
                () -> inWsl(system, NOBODY_ANSWERS).ensureNvidiaContainerToolkit());

        assertSystemUntouched(system);
        assertEquals(Collections.emptyList(), system.commandsContaining("apt-get"));
        assertTrue(failure.getMessage().contains("-Ddocker.allow.system.changes=true"), failure.getMessage());
    }

    @Test
    @DisplayName("with consent the NVIDIA toolkit is installed as root and leaves no sudo rule")
    void toolkitLeavesNoSudoRule() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu();

        assertThrows(IOException.class, () -> inWsl(system, YES).installNvidiaContainerToolkit());

        assertEquals(Collections.emptyList(), system.commandsContaining("NOPASSWD"));
        assertEquals(1, system.commandsContaining(AS_ROOT + "apt-get install -y nvidia-container-toolkit").size());
        assertEquals(5, system.rootCommands().size());
        assertEquals(Collections.emptyList(), system.commandsContaining("sudo"));
    }

    @Test
    @DisplayName("the daemon can be stopped by a user whose only sudo rule is the one for dockerd")
    void stoppingNeedsNoSudoRule() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu();

        inWsl(system, NOBODY_ANSWERS).stopWslDaemon();

        assertEquals(1, system.rootCommands().size());
        assertTrue(system.rootCommands().get(0).contains("pkill -f 'dockerd"));
        assertEquals(Collections.emptyList(), system.commandsContaining("sudo"));
    }

    @Test
    @DisplayName("the distributions are read also when WSL_UTF8 changes the encoding of the list")
    void listInUtf8IsRead() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("wsl -l -v", 0, "  NAME STATE VERSION\n* Ubuntu Running 2\n");

        assertTrue(new TestProvider(system, NOBODY_ANSWERS).selectWsl2());
        assertEquals(1, system.commandsContaining("wsl -d Ubuntu -e bash -c echo test").size());
    }

    @Test
    @DisplayName("a WSL1 distribution with a 2 in its name is not taken for WSL2")
    void wsl1IsNotUsed() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("wsl -l -v", 0, "  NAME STATE VERSION\n* Ubuntu-22.04 Running 1\n");

        assertFalse(new TestProvider(system, NOBODY_ANSWERS).selectWsl2());
    }

    private static WindowsDockerProvider inWsl(FakeSystem system, SetupConsent consent) {
        WindowsDockerProvider provider = new TestProvider(system, consent);
        assertTrue(provider.selectWsl2());
        return provider;
    }
}
