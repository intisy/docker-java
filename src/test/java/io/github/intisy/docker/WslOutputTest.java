package io.github.intisy.docker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * That the notices wsl.exe writes itself are told apart from the output of the command.
 */
@Tag("unit")
public class WslOutputTest {

    private static final String NOTICE = "wsl: Failed to mount D:\\foreign\n";
    private static final SetupConsent YES = new SetupConsent(question -> "y");
    private static final SetupConsent NOBODY_ANSWERS = new SetupConsent(question -> null);

    @RegisterExtension
    final SetupSettings settings = new SetupSettings();

    private static Exception startFails(FakeSystem system, SetupConsent consent) {
        return assertThrows(Exception.class, () -> new TestProvider(system, consent).start());
    }

    @Test
    @DisplayName("WSL is told to write UTF-8, whatever process the library starts")
    void wslWritesUtf8() {
        assertEquals("1", ProcessStarter.prepare("wsl", "-l", "-v").environment().get("WSL_UTF8"));
        assertTrue(ProcessStarter.prepare("wsl").redirectErrorStream());
    }

    @Test
    @DisplayName("a real process of the library sees the variable")
    void systemStarterSetsUtf8() throws Exception {
        boolean onWindows = System.getProperty("os.name").toLowerCase().contains("win");
        Process process = onWindows ? ProcessStarter.SYSTEM.start("cmd", "/c", "echo %WSL_UTF8%")
                : ProcessStarter.SYSTEM.start("sh", "-c", "echo $WSL_UTF8");

        assertEquals("1", new String(IOUtils.readAllBytes(process.getInputStream())).trim());
    }

    @Test
    @DisplayName("a notice in the list of distributions is no distribution")
    void noticeIsNotDistribution() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("wsl -l -v", 0, "wsl: Unknown key in .wslconfig: 2\n  NAME STATE VERSION\n");

        assertFalse(new TestProvider(system, NOBODY_ANSWERS).selectWsl2());
    }

    @Test
    @DisplayName("a notice is no proof that socat is installed")
    void noticeIsNotSocat() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("command -v socat", 0, NOTICE);

        startFails(system, YES);

        assertEquals(1, system.commandsContaining("apt-get install -y -qq socat").size());
    }

    @Test
    @DisplayName("a notice is no proof that Docker is installed")
    void noticeIsNotDocker() {
        Exception failure = startFails(FakeSystem.windowsUserWithUbuntu().answer("command -v dockerd", 0, NOTICE), NOBODY_ANSWERS);

        assertTrue(failure.getMessage().contains("Docker is not installed in WSL"), failure.getMessage());
    }

    @Test
    @DisplayName("a notice is no proof that the installation of Docker worked")
    void noticeIsNotInstalledDocker() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answersInTurn("command -v dockerd", "", NOTICE);

        Exception failure = startFails(system, YES);

        assertEquals(1, system.commandsContaining("https://get.docker.com").size());
        assertTrue(failure instanceof IOException && failure.getMessage().contains("could not be verified"), failure.toString());
    }

    @Test
    @DisplayName("a notice in the output of a root command is not its answer")
    void noticeIsNotAnswerOfRootCommand() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answersInTurn("sudo -n dockerd --version", "no", "yes")
                .answer("cmp -s", 0, NOTICE);

        Exception failure = startFails(system, YES);

        assertFalse(failure.getMessage().contains("already exists"), failure.getMessage());
        assertEquals(1, system.commandsContaining("sudo -n dockerd -H").size());
    }

    @Test
    @DisplayName("output that only contains the word wsl is kept")
    void outputWithTheWordIsKept() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("sudo -n dockerd --version", 0, "yes")
                .answer("echo $HOME", 0, "/home/wsl: user");

        startFails(system, NOBODY_ANSWERS);

        assertTrue(system.commandsContaining("sudo -n dockerd -H").get(0).contains("--data-root '/home/wsl: user/"));
    }

    @Test
    @DisplayName("output is read as UTF-8")
    void outputIsUtf8() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("sudo -n dockerd --version", 0, "yes")
                .answer("echo $HOME", 0, "/home/j\u00fcrgen");

        startFails(system, NOBODY_ANSWERS);

        assertTrue(system.commandsContaining("sudo -n dockerd -H").get(0).contains("'/home/j\u00fcrgen/"));
    }

    @Test
    @DisplayName("no search for dockerd finds the shell that carries it")
    void searchDoesNotFindItself() {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu().answer("sudo -n dockerd --version", 0, "yes")
                .keepsRunning("sudo -n dockerd -H");

        startFails(system, NOBODY_ANSWERS);

        assertFalse(system.commandsContaining("pgrep").isEmpty());
        for (String command : system.commandsContaining("pgrep")) {
            assertTrue(command.contains("pgrep -x dockerd") || command.contains("pgrep -a -x dockerd")
                    || command.contains("pgrep -f '^dockerd ") || command.contains("pgrep -u 0 -x dockerd"), command);
        }
    }
}
