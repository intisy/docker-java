package io.github.intisy.docker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the Windows setup does to the system with and without consent, against {@link FakeSystem}.
 */
@Tag("unit")
public class WindowsSetupConsentTest {

    private static final SetupConsent NOBODY_ANSWERS = new SetupConsent(question -> null);
    private static final SetupConsent YES = new SetupConsent(question -> "y");

    private String originalSetting;

    @BeforeEach
    void unsetProperty() {
        originalSetting = System.getProperty(SetupConsent.PROPERTY);
        System.clearProperty(SetupConsent.PROPERTY);
    }

    @AfterEach
    void restoreProperty() {
        if (originalSetting == null) {
            System.clearProperty(SetupConsent.PROPERTY);
        } else {
            System.setProperty(SetupConsent.PROPERTY, originalSetting);
        }
    }

    @Test
    @DisplayName("without an answer no sudo rule for dockerd is written, and the error says what to set or run")
    void noAnswerWritesNoDockerdRule() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu();

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> new WindowsDockerProvider(system, NOBODY_ANSWERS).start());

        assertEquals(Collections.emptyList(), system.rootCommands());
        assertTrue(failure.getMessage().contains("-Ddocker.auto.setup=true"), failure.getMessage());
        assertTrue(failure.getMessage().contains("/etc/sudoers.d/dockerd"), failure.getMessage());
    }

    @Test
    @DisplayName("with consent the rule covers dockerd only")
    void consentWritesDockerdRuleOnly() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu();

        assertThrows(RuntimeException.class, () -> new WindowsDockerProvider(system, YES).start());

        assertEquals(1, system.commandsContaining("alice ALL=(ALL) NOPASSWD: /usr/bin/dockerd").size());
        assertEquals(1, system.rootCommands().size());
    }

    @Test
    @DisplayName("a warning in place of the user name is not written into a sudo rule")
    void unusableUserNameWritesNoRule() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("whoami", 0, "wsl: some warning\nalice");

        assertThrows(IOException.class, () -> new WindowsDockerProvider(system, YES).start());

        assertEquals(Collections.emptyList(), system.rootCommands());
    }

    @Test
    @DisplayName("without an answer Docker is not installed in WSL")
    void noAnswerInstallsNoDocker() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("command -v dockerd", 1, "");

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> new WindowsDockerProvider(system, NOBODY_ANSWERS).start());

        assertEquals(Collections.emptyList(), system.rootCommands());
        assertTrue(failure.getMessage().contains("-Ddocker.auto.setup=true"), failure.getMessage());
        assertTrue(failure.getMessage().contains("https://get.docker.com"), failure.getMessage());
    }

    @Test
    @DisplayName("without an answer socat is not installed")
    void noAnswerInstallsNoSocat() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("hostname -I", 0, "172.20.0.2");

        assertThrows(RuntimeException.class, () -> new WindowsDockerProvider(system, NOBODY_ANSWERS).start());

        assertEquals(Collections.emptyList(), system.commandsContaining("apt-get install"));
    }

    @Test
    @DisplayName("no sudo command can wait for a password")
    void sudoNeverWaitsForPassword() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("hostname -I", 0, "172.20.0.2")
                .answer("command -v socat", 0, "/usr/bin/socat");

        assertThrows(RuntimeException.class, () -> new WindowsDockerProvider(system, NOBODY_ANSWERS).start());

        assertFalse(system.commandsContaining("sudo ").isEmpty());
        for (String command : system.commandsContaining("sudo ")) {
            assertEquals(command, command.replaceAll("sudo (?!-n )", "sudo -n "));
        }
    }

    @Test
    @DisplayName("without an answer Ubuntu is not installed and no elevation prompt opens")
    void noAnswerInstallsNoUbuntu() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("wsl -l -v", 1, "");

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> new WindowsDockerProvider(system, NOBODY_ANSWERS).start());

        assertEquals(Collections.emptyList(), system.commandsContaining("powershell"));
        assertTrue(failure.getMessage().contains("-Ddocker.auto.setup=true"), failure.getMessage());
        assertTrue(failure.getMessage().contains("wsl --install -d Ubuntu"), failure.getMessage());
    }

    @Test
    @DisplayName("without an answer an administrator's process enables no Windows feature")
    void noAnswerEnablesNoFeatureAsAdministrator() {
        FakeSystem system = new FakeSystem().answer("Get-WindowsOptionalFeature", 0, "Disabled");

        RuntimeException failure = assertThrows(RuntimeException.class, () -> WindowsFeatures.ensureEnabled(
                WindowsFeatures.CONTAINERS, null, system, NOBODY_ANSWERS));

        assertEquals(Collections.emptyList(), system.commandsContaining("Enable-WindowsOptionalFeature"));
        assertTrue(failure.getMessage().contains("-Ddocker.auto.setup=true"), failure.getMessage());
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

    @Test
    @DisplayName("without an answer the NVIDIA toolkit is not installed")
    void noAnswerInstallsNoToolkit() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("nvidia-smi", 0, "RTX");

        IOException failure = assertThrows(IOException.class,
                () -> inWsl(system, NOBODY_ANSWERS).ensureNvidiaContainerToolkit());

        assertEquals(Collections.emptyList(), system.rootCommands());
        assertEquals(Collections.emptyList(), system.commandsContaining("apt-get"));
        assertTrue(failure.getMessage().contains("-Ddocker.auto.setup=true"), failure.getMessage());
    }

    @Test
    @DisplayName("with consent the NVIDIA toolkit is installed as root and leaves no sudo rule")
    void toolkitLeavesNoSudoRule() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu();

        assertThrows(IOException.class, () -> inWsl(system, YES).installNvidiaContainerToolkit());

        assertEquals(Collections.emptyList(), system.commandsContaining("NOPASSWD"));
        assertEquals(1, system.commandsContaining("-u root -e bash -c apt-get install -y nvidia-container-toolkit").size());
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

    private static WindowsDockerProvider inWsl(FakeSystem system, SetupConsent consent) {
        WindowsDockerProvider provider = new WindowsDockerProvider(system, consent);
        assertTrue(provider.selectWsl2());
        return provider;
    }
}
