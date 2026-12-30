package io.github.intisy.docker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the command that removes the instance directory in a real bash, on a temporary directory and with
 * a list of mounts from a file. Neither root nor WSL is involved: pgrep and umount are replaced.
 */
@Tag("unit")
public class WslDirectoryRemovalTest {

    private static final Path GIT_BASH = Paths.get("C:/Program Files/Git/usr/bin/bash.exe");
    private static final boolean ON_WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final String ROOT_MOUNT = "/dev/sdc / ext4 rw,relatime 0 0\n";

    @RegisterExtension
    final SetupSettings settings = new SetupSettings();

    @TempDir
    Path temporary;
    private Path home;
    private Path mounts;
    private String instanceId;
    private Path namesakeOfHomeAsPattern;
    private String dockerd = "return 1";

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(ON_WINDOWS ? Files.exists(GIT_BASH) : System.getProperty("os.name").equals("Linux"));
        home = Files.createDirectory(temporary.toRealPath().resolve("a [b] c"));
        mounts = temporary.resolve("mounts");
    }

    @Test
    @DisplayName("without a mount the folder is removed, and the one beside it stays")
    void removesWithoutMounts() throws Exception {
        assertEquals("", stopWith(ROOT_MOUNT + "/dev/sdc @y/data/volumes/mine/_data ext4 rw 0 0\n"
                + "/dev/sdc /elsewhere@ ext4 rw 0 0\n"));
        assertFalse(Files.exists(volumeFile()));
        assertTrue(Files.exists(home));
    }

    @Test
    @DisplayName("with a mount below the folder nothing is removed, and the mount is named")
    void keepsWithMountBelow() throws Exception {
        namesakeOfHomeAsPattern = temporary.resolve("a b c");
        String output = stopWith(ROOT_MOUNT + "/dev/sdc @/data/volumes/mine/_data ext4 rw,relatime 0 0\n");

        assertTrue(output.contains("/data/volumes/mine/_data"), output);
        assertTrue(Files.exists(volumeFile()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"my app 2", "a 07", "100% 5%d %s", "back\\slash \\134 7", "tab\t1 # 3"})
    @DisplayName("a name that the kernel escapes is recognized, also before a digit")
    void keepsWithEscapedName(String name) throws Exception {
        assumeFalse(ON_WINDOWS && (name.contains("\\") || name.contains("\t")), "Windows has no such names");
        home = Files.createDirectory(home.resolveSibling(name));

        String output = stopWith(ROOT_MOUNT + "/dev/sdc @/data/volumes/mine/_data ext4 rw,relatime 0 0\n");

        assertTrue(output.contains(name + "/.docker-java/"), output);
        assertTrue(Files.exists(volumeFile()));
    }

    @Test
    @DisplayName("a mount on the folder itself keeps it, also as the last line without a line end")
    void keepsWithMountOnFolder() throws Exception {
        stopWith(ROOT_MOUNT + "/dev/sdc @ ext4 rw 0 0");

        assertTrue(Files.exists(volumeFile()));
    }

    @Test
    @DisplayName("a list of mounts that cannot be read or is empty keeps the folder")
    void keepsWithoutList() throws Exception {
        assertEquals("because the mounts cannot be read", stopWith(null));
        assertTrue(Files.exists(volumeFile()));
        assertEquals("because the mounts cannot be read", stopWith(""));
        assertTrue(Files.exists(volumeFile()));
    }

    @Test
    @DisplayName("a dockerd that still runs keeps the folder")
    void keepsWhileRunning() throws Exception {
        dockerd = "return 0";

        assertFalse(stopWith(ROOT_MOUNT).isEmpty());
        assertTrue(Files.exists(volumeFile()));
    }

    @Test
    @DisplayName("behind a link the mount is found by the resolved path")
    void keepsBehindLink() throws Exception {
        assumeFalse(ON_WINDOWS, "Git Bash resolves a link into its own /tmp, and making one needs a privilege");
        Path real = home;
        home = temporary.resolve("link");
        Files.createSymbolicLink(home, real);

        stopWith(ROOT_MOUNT + "/dev/sdc @/data/volumes/mine/_data ext4 rw 0 0\n", real);

        assertTrue(Files.exists(volumeFile()));
    }

    private Path volumeFile() {
        return instance(home).resolve("data/volumes/mine/_data/precious");
    }

    private Path instance(Path base) {
        return base.resolve(".docker-java/instances").resolve(instanceId);
    }

    private String stopWith(String mountLines) throws Exception {
        return stopWith(mountLines, home);
    }

    /**
     * @param mountLines what the kernel lists, with {@code @} for the instance directory below {@code mountedBase}
     */
    private String stopWith(String mountLines, Path mountedBase) throws Exception {
        FakeSystem system = FakeSystem.windowsUserWithUbuntu()
                .answer("sudo -n dockerd --version", 0, "yes")
                .answer("echo $HOME", 0, forBash(home))
                .keepsRunning("sudo -n dockerd -H").keepsRunning("read -r && exit");
        TestProvider provider = new TestProvider(system, new SetupConsent(question -> null));
        provider.ownDaemonAnswers = true;
        provider.start();
        instanceId = provider.getInstanceId();
        Files.createDirectories(volumeFile().getParent());
        Files.write(volumeFile(), new byte[]{1});
        if (namesakeOfHomeAsPattern != null) {
            Files.createDirectories(instance(namesakeOfHomeAsPattern));
        }
        Files.deleteIfExists(mounts);
        if (mountLines != null) {
            String mounted = forBash(instance(mountedBase).toRealPath()).replace("\\", "\\134").replace(" ", "\\040")
                    .replace("\t", "\\011").replace("#", "\\043");
            Files.write(mounts, mountLines.replace("@", mounted).getBytes(StandardCharsets.UTF_8));
        }
        provider.stop();
        List<String> removals = system.commandsContaining("rm -rf");
        assertEquals(1, removals.size());
        return runInBash(removals.get(0));
    }

    private String runInBash(String command) throws IOException, InterruptedException {
        String script = command.substring(command.indexOf(" -c ") + 4).replace("/proc/self/mounts", "'" + forBash(mounts) + "'");
        ProcessBuilder builder = new ProcessBuilder(ON_WINDOWS ? GIT_BASH.toString() : "/bin/bash", "-c",
                "pgrep() { " + dockerd + "; }; umount() { return 1; }; sleep() { :; }; " + script).redirectErrorStream(true);
        if (ON_WINDOWS) {
            builder.environment().put("PATH", GIT_BASH.getParent().toString());
        }
        Process process = builder.start();
        process.getOutputStream().close();
        String output = new String(IOUtils.readAllBytes(process.getInputStream()), StandardCharsets.UTF_8);
        process.waitFor();
        return output.trim();
    }

    private static String forBash(Path path) {
        String text = ON_WINDOWS ? path.toString().replace('\\', '/') : path.toString();
        return text.matches("[A-Za-z]:.*") ? "/" + Character.toLowerCase(text.charAt(0)) + text.substring(2) : text;
    }
}
