package io.github.intisy.docker;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static io.github.intisy.docker.IOUtils.readAllBytes;

/**
 * Windows-specific Docker provider.
 * Supports both native Windows containers (requires admin) and WSL2-based Docker (no admin required).
 * Supports multiple simultaneous instances.
 * <p>
 * When running without administrator privileges, the provider will attempt to use WSL2.
 * What changes the system or runs as root in WSL (installing a WSL distro, Docker or socat, starting
 * the Docker service, opening a TCP port to it, adding a sudo rule for dockerd, enabling a Windows
 * feature) needs the user's consent:
 * <ul>
 *   <li>{@code -Ddocker.allow.system.changes=true} - consent, without asking</li>
 *   <li>unset (default) - ask on the console; without a console or an answer nothing is changed</li>
 *   <li>{@code -Ddocker.auto.setup=false} - never, whatever else is set; the exception says what to
 *       run instead</li>
 * </ul>
 * Two things run as root in WSL without a question, whatever is set: {@link #start()} runs dockerd through
 * a sudo rule that already allows it without a password, and {@link #stop()} ends the dockerd this
 * provider started and removes its directory, as root, as does a guard that ends dockerd when the program
 * is gone without it.
 *
 * @author Finn Birich
 */
public class WindowsDockerProvider extends DockerProvider {
    private static final Logger log = LoggerFactory.getLogger(WindowsDockerProvider.class);

    private static final String DOCKER_DOWNLOAD_URL = "https://download.docker.com/win/static/stable/%s/docker-%s.zip";
    private static final Path DOCKER_PATH = DOCKER_DIR.resolve("docker/dockerd.exe");
    private static final Path DOCKER_VERSION_FILE = DOCKER_DIR.resolve(".docker-version");
    private static final String DOCKERD_SUDO_RULE_FILE = "/etc/sudoers.d/dockerd";
    private static final String MANUAL_SUDO_RULE_FILE = "/etc/sudoers.d/docker-java-dockerd";
    /** Names the user by number, which sudo takes for every user name, and touches no file but its own. */
    private static final String DOCKERD_SUDO_RULE_COMMAND =
            "echo \"#$(id -u) ALL=(ALL) NOPASSWD: /usr/bin/dockerd\" | sudo tee " + MANUAL_SUDO_RULE_FILE
            + " && sudo chmod 440 " + MANUAL_SUDO_RULE_FILE;
    private static final int FORWARDED_PORT = 2375;
    private static final int FIRST_OWN_PORT = FORWARDED_PORT + 1;
    private static final int OWN_PORTS = 999;
    private static final int PORT_ATTEMPTS = 5;
    /**
     * The state comes first, so that a list that was cut short has no status at its end. While WSL boots,
     * the service is only a queued job.
     */
    private static final String LIST_DOCKERDS = "if grep -qx systemd /proc/1/comm; then "
            + "systemctl show -p ActiveState -p Job docker.service || echo unknown; fi; pgrep -a -x dockerd; echo status $?";
    private static final Pattern NO_FOREIGN_DOCKERD = Pattern.compile("((ActiveState=(inactive|failed)|Job=0?)\\n)*"
            + "(status 1|(\\d+ dockerd .* --data-root .+/instances/[^/]+/data .*\\n)+status 0)");
    private static final String UNREADABLE = "unreadable";
    private static final String INSTALLED_DOCKER_ID = "if [ -r /var/run/docker.sock ] && [ -w /var/run/docker.sock ]; then "
            + "docker -H unix:///var/run/docker.sock info --format {{.ID}} 2>/dev/null; "
            + "elif [ -S /var/run/docker.sock ]; then echo " + UNREADABLE + "; fi";
    private static final String KEPT = "because";
    /**
     * Runs socat until socat or the standard input ends, then kills it and the children that serve its
     * connections, which is why it gets a process group of its own. A command in the background reads
     * from /dev/null, so cat gets the standard input as descriptor 3.
     */
    private static final String FORWARDER_COMMAND = String.format("exec 3<&0; "
            + "setsid socat TCP-LISTEN:%d,bind=127.0.0.1,reuseaddr,fork UNIX-CONNECT:/var/run/docker.sock </dev/null 3<&- & "
            + "child=$!; trap 'kill -9 -- -$child $child $!' EXIT; trap exit HUP INT TERM; cat <&3 >/dev/null & wait -n", FORWARDED_PORT);
    private static final String DOCKER_INSTALL_COMMANDS =
            "'curl -fsSL https://get.docker.com | sh' and 'sudo usermod -aG docker $USER'";
    private static final Pattern LINUX_USER_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");

    private final String instanceId;
    
    private final Path instanceDir;
    private final String pipeName;
    private final Path dockerPipePath;
    private final Path dataDir;
    private final Path execDir;

    private DockerClient dockerClient;
    private Process dockerProcess;
    private HeldProcess wslDaemon;
    /** Ends the daemon as root when this program is gone, which the user that started it may not do. */
    private HeldProcess wslDaemonGuard;
    private String wslInstanceDirectory;
    private Thread exitHook;
    private final Object startLock = new Object();
    private boolean usingWsl2 = false;
    private final ProcessStarter processes;
    private final SetupConsent consent;

    public WindowsDockerProvider() {
        this(ProcessStarter.SYSTEM, new SetupConsent());
    }

    WindowsDockerProvider(ProcessStarter processes, SetupConsent consent) {
        this.processes = processes;
        this.consent = consent;
        this.instanceId = UUID.randomUUID().toString().substring(0, 8);
        Path baseDir = getBaseDirectory();
        this.instanceDir = baseDir.resolve("instances").resolve(instanceId);
        this.pipeName = "docker_java_" + instanceId;
        this.dockerPipePath = Paths.get("\\\\.\\pipe\\" + pipeName);
        this.dataDir = instanceDir.resolve("data");
        this.execDir = instanceDir.resolve("exec");
        log.debug("Created WindowsDockerProvider with instance ID: {}", instanceId);
    }

    /**
     * Runs a command in WSL as root, which needs neither sudo nor a sudo rule.
     *
     * @return Combined stdout/stderr output without the notices of WSL, trimmed
     */
    private String runWslCommandAsRoot(String command, int timeoutSeconds) {
        return runInWsl(timeoutSeconds, "wsl", "-d", wslDistro, "-u", "root", "-e", "bash", "-c", command);
    }

    private String runWslCommand(String command, int timeoutSeconds) {
        return runInWsl(timeoutSeconds, "wsl", "-d", wslDistro, "-e", "bash", "-c", command);
    }

    private String runInWsl(int timeoutSeconds, String... command) {
        try {
            ProcessRunner.Result result = ProcessRunner.run(processes, TimeUnit.SECONDS.toMillis(timeoutSeconds), command);
            if (result.timedOut) {
                log.warn("WSL command timed out after {} seconds", timeoutSeconds);
            }
            return withoutWslNotices(result.output);
        } catch (IOException e) {
            log.debug("WSL command failed: {}", e.getMessage());
            return "";
        }
    }

    /**
     * Lets a cleanup finish on an interrupted thread, on which every wait would end at once.
     */
    private static void evenIfInterrupted(Runnable cleanup) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            cleanup.run();
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * @implNote wsl.exe writes its own notices, such as a drive it could not mount, between the output
     * of the command.
     */
    private static String withoutWslNotices(String output) {
        StringBuilder kept = new StringBuilder();
        for (String line : output.split("\\R")) {
            if (line.startsWith("wsl: ")) {
                log.debug("Left out a notice of WSL: {}", line);
            } else {
                kept.append(line).append('\n');
            }
        }
        return kept.toString().trim();
    }

    @Override
    public String getInstanceId() {
        return instanceId;
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public void ensureInstalled() throws IOException {
        if (usingWsl2) {
            ensureWsl2DockerInstalled();
            return;
        }
        
        boolean autoUpdate = Boolean.parseBoolean(System.getProperty("docker.auto.update", "true"));
        String latestVersion = DockerVersionFetcher.getLatestVersion();
        boolean needsUpdate = true;

        if (Files.exists(DOCKER_PATH)) {
            if (autoUpdate && Files.exists(DOCKER_VERSION_FILE)) {
                String installedVersion = new String(Files.readAllBytes(DOCKER_VERSION_FILE)).trim();
                if (!installedVersion.equals(latestVersion)) {
                    log.info("Newer Docker version available. Updating from {} to {}", installedVersion, latestVersion);
                } else {
                    log.info("Docker is up to date ({})", latestVersion);
                    needsUpdate = false;
                }
            } else if (!autoUpdate) {
                needsUpdate = false;
            }
        }

        if (needsUpdate) {
            log.info("Docker installation is incomplete or outdated. Re-installing...");

            Path dockerInstallDir = DOCKER_DIR.resolve("docker");
            if (Files.exists(dockerInstallDir)) {
                try (java.util.stream.Stream<Path> walk = Files.walk(dockerInstallDir)) {
                    walk.sorted(java.util.Comparator.reverseOrder())
                            .map(Path::toFile)
                            .forEach(File::delete);
                }
            }

            String arch = getArch();
            String dockerUrl = String.format(DOCKER_DOWNLOAD_URL, arch, latestVersion);
            downloadAndExtract(dockerUrl);
            Files.write(DOCKER_VERSION_FILE, latestVersion.getBytes());
        }
    }

    private void ensureWsl2DockerInstalled() throws IOException {
        log.info("Checking Docker installation in WSL2 (distro: {})...", wslDistro);
        
        String dockerd = runWslCommand("command -v dockerd", 10);
        if (dockerd.isEmpty()) {
            log.info("Docker not found in WSL2");
            installDockerInWsl2();
        } else {
            log.info("Docker is already installed in WSL2 at: {}", dockerd);
        }
    }

    public boolean isNvidiaContainerToolkitInstalled() {
        if (!usingWsl2 || wslDistro == null) {
            return false;
        }
        
        String result = runWslCommand("command -v nvidia-container-toolkit && echo installed || echo missing", 5);
        return result.contains("installed");
    }

    public boolean isNvidiaGpuAvailable() {
        if (!usingWsl2 || wslDistro == null) {
            return false;
        }
        
        String result = runWslCommand("nvidia-smi --query-gpu=name --format=csv,noheader 2>/dev/null | head -1", 10);
        boolean available = !result.isEmpty() && !result.contains("not found") && !result.contains("error");
        log.debug("NVIDIA GPU check result: {} (available: {})", result.trim(), available);
        return available;
    }

    /**
     * Install NVIDIA Container Toolkit in WSL2.
     * This enables GPU passthrough to Docker containers.
     * <p>
     * Runs as root through {@code wsl -u root} once the user consented (see the class description),
     * and leaves no sudo rule behind.
     *
     * @throws IOException if installation fails
     */
    public void installNvidiaContainerToolkit() throws IOException {
        if (!usingWsl2 || wslDistro == null) {
            throw new IOException("NVIDIA Container Toolkit can only be installed in WSL2 mode");
        }
        
        if (!consent.isGiven("The NVIDIA Container Toolkit needs to be installed in WSL (" + wslDistro + ").\n" +
                "This adds NVIDIA's package repository and its key, installs nvidia-container-toolkit\n" +
                "and configures Docker to use it, all as root inside WSL.")) {
            printManualInstallInstructions();
            throw new IOException(SetupConsent.refusal("The NVIDIA Container Toolkit is not installed in WSL (" + wslDistro + ").",
                    "https://docs.nvidia.com/datacenter/cloud-native/container-toolkit/latest/install-guide.html"));
        }

        log.info("Installing NVIDIA Container Toolkit in WSL2 (distro: {})...", wslDistro);
        log.info("This may take a few minutes...");

        try {
            log.info("Adding NVIDIA GPG key...");
            String gpgKeyCmd = "curl -fsSL https://nvidia.github.io/libnvidia-container/gpgkey | " +
                    "gpg --dearmor -o /usr/share/keyrings/nvidia-container-toolkit-keyring.gpg --yes 2>&1";
            String gpgResult = runWslCommandAsRoot(gpgKeyCmd, 60);
            log.debug("GPG key result: {}", gpgResult);
            
            log.info("Adding NVIDIA repository...");
            String repoCmd = "curl -s -L https://nvidia.github.io/libnvidia-container/stable/deb/nvidia-container-toolkit.list | " +
                    "sed 's#deb https://#deb [signed-by=/usr/share/keyrings/nvidia-container-toolkit-keyring.gpg] https://#g' | " +
                    "tee /etc/apt/sources.list.d/nvidia-container-toolkit.list > /dev/null 2>&1 && echo ok";
            String repoResult = runWslCommandAsRoot(repoCmd, 60);
            log.debug("Repo add result: {}", repoResult);
            
            log.info("Updating package lists...");
            String updateResult = runWslCommandAsRoot("apt-get update 2>&1", 180);
            log.debug("apt update result: {}", updateResult);
            
            log.info("Installing nvidia-container-toolkit package...");
            String installResult = runWslCommandAsRoot(
                    "apt-get install -y nvidia-container-toolkit 2>&1", 600);
            log.debug("Install result: {}", installResult);
            
            log.info("Configuring Docker to use NVIDIA runtime...");
            String configResult = runWslCommandAsRoot("nvidia-ctk runtime configure --runtime=docker 2>&1", 60);
            log.debug("Config result: {}", configResult);
            
            if (isNvidiaContainerToolkitInstalled()) {
                log.info("NVIDIA Container Toolkit installed successfully!");
            } else {
                throw new IOException("Installation completed but toolkit not found. Check output above for errors.");
            }
            
        } catch (Exception e) {
            log.error("Failed to install NVIDIA Container Toolkit: {}", e.getMessage());
            log.error("");
            printManualInstallInstructions();
            throw new IOException("Failed to install NVIDIA Container Toolkit: " + e.getMessage(), e);
        }
    }

    private void printManualInstallInstructions() {
        log.error("You can install it manually by running these commands in WSL ({}):", wslDistro);
        log.error("  curl -fsSL https://nvidia.github.io/libnvidia-container/gpgkey | sudo gpg --dearmor -o /usr/share/keyrings/nvidia-container-toolkit-keyring.gpg --yes");
        log.error("  curl -s -L https://nvidia.github.io/libnvidia-container/stable/deb/nvidia-container-toolkit.list | \\");
        log.error("    sed 's#deb https://#deb [signed-by=/usr/share/keyrings/nvidia-container-toolkit-keyring.gpg] https://#g' | \\");
        log.error("    sudo tee /etc/apt/sources.list.d/nvidia-container-toolkit.list");
        log.error("  sudo apt-get update");
        log.error("  sudo apt-get install -y nvidia-container-toolkit");
        log.error("  sudo nvidia-ctk runtime configure --runtime=docker");
    }

    public void ensureNvidiaContainerToolkit() throws IOException {
        if (!usingWsl2 || wslDistro == null) {
            log.debug("Not using WSL2, skipping NVIDIA toolkit check");
            return;
        }
        
        if (!isNvidiaGpuAvailable()) {
            log.debug("No NVIDIA GPU detected, skipping toolkit installation");
            return;
        }
        
        if (isNvidiaContainerToolkitInstalled()) {
            log.debug("NVIDIA Container Toolkit is already installed");
            return;
        }
        
        log.info("NVIDIA GPU detected but Container Toolkit not installed. Installing automatically...");
        installNvidiaContainerToolkit();
    }
    
    private void installDockerInWsl2() throws IOException {
        log.info("Docker is not installed in WSL2 (distro: {})", wslDistro);

        if (consent.isGiven("Docker needs to be installed in WSL (" + wslDistro + ").\n" +
                "This will run 'curl -fsSL https://get.docker.com | sh' as root inside WSL\n" +
                "and add your user to the docker group.")) {
            String wslUser = requireWslUser(DOCKER_INSTALL_COMMANDS);
            log.info("Installing Docker in WSL2 automatically...");

            log.info("Running Docker install script (this may take a few minutes)...");
            String installResult = runWslCommandAsRoot("curl -fsSL https://get.docker.com | sh 2>&1", 600);
            log.debug("Docker install result: {}", installResult);

            log.info("Adding user '{}' to docker group...", wslUser);
            String groupResult = runWslCommandAsRoot("usermod -aG docker " + wslUser, 10);
            log.debug("usermod result: {}", groupResult);

            String verifyStr = runWslCommand("command -v dockerd", 10);

            if (verifyStr.isEmpty()) {
                log.error("Automatic Docker installation may have failed. Please check the output above.");
                log.error("You can also try installing manually:");
                printDockerManualInstallInstructions();
                throw new IOException("Docker installation in WSL2 could not be verified.");
            }

            log.info("Docker installed successfully in WSL2 at: {}", verifyStr);
            return;
        }

        log.error("Docker is not installed in WSL2. Install it with:");
        printDockerManualInstallInstructions();
        throw new RuntimeException(SetupConsent.refusal("Docker is not installed in WSL (" + wslDistro + ").",
                "in 'wsl -d " + wslDistro + "' run " + DOCKER_INSTALL_COMMANDS
                        + ", then 'wsl --shutdown' in Windows."));
    }

    private void printDockerManualInstallInstructions() {
        log.error("  wsl -d {}", wslDistro);
        log.error("  curl -fsSL https://get.docker.com | sh");
        log.error("  sudo usermod -aG docker $USER");
        log.error("  exit");
        log.error("");
        log.error("Then restart WSL:");
        log.error("  wsl --shutdown");
        log.error("  wsl -d {}", wslDistro);
    }

    private String getArch() {
        String osArch = System.getProperty("os.arch");
        if ("amd64".equals(osArch)) {
            return "x86_64";
        }
        throw new UnsupportedOperationException("Unsupported architecture: " + osArch);
    }

    private void downloadAndExtract(String urlString) throws IOException {
        log.debug("Downloading and extracting {}...", urlString);
        URL url = new URL(urlString);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setRequestMethod("GET");

        if (connection.getResponseCode() != 200) {
            throw new IOException("Failed to download file from " + urlString + ". Status code: " + connection.getResponseCode());
        }

        try (InputStream is = connection.getInputStream();
             ZipInputStream zis = new ZipInputStream(is)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (!entry.isDirectory()) {
                    Path outputPath = DOCKER_DIR.resolve(entry.getName());
                    Files.createDirectories(outputPath.getParent());
                    Files.copy(zis, outputPath, StandardCopyOption.REPLACE_EXISTING);
                }
                zis.closeEntry();
            }
        }
    }

    private void createInstanceDirectories() throws IOException {
        Files.createDirectories(instanceDir);
        Files.createDirectories(dataDir);
        Files.createDirectories(execDir);
    }

    @Override
    public void start() throws IOException, InterruptedException {
        synchronized (startLock) {
            if (isRunning()) {
                log.info("Docker runs already (instance: {})", instanceId);
                return;
            }
            endOwnWslDaemon();
            startStopped();
        }
    }

    private boolean isRunning() {
        return usingExistingDaemon && forwarder != null && forwarder.isAlive()
                || wslDaemon != null && wslDaemon.isAlive()
                || dockerProcess != null && dockerProcess.isAlive();
    }

    private void startStopped() throws IOException, InterruptedException {
        log.info("Starting Docker (instance: {})...", instanceId);
        
        boolean isAdmin = WindowsElevation.isAdministrator(processes);
        log.debug("Administrator check result: {}", isAdmin);

        if (isAdmin) {
            log.info("Running with administrator privileges. Using native Windows Docker");
            WindowsFeatures.ensureEnabled(WindowsFeatures.CONTAINERS, null, processes, consent);
            startNativeDocker();
        } else {
            log.info("Not running as administrator. Checking for WSL2...");
            if (selectWsl2()) {
                log.info("WSL2 is available. Using Docker in WSL2 with distro: {}", wslDistro);
                startWsl2Docker();
            } else {
                log.error("Docker requires either administrator privileges or a usable WSL2 Linux distribution.");
                log.error("No usable WSL2 Linux distribution was found (WSL is missing, or only Docker Desktop's internal distros exist).");

                if (!consent.isGiven("Docker needs a Linux distribution in WSL2.\n" +
                        "This runs 'wsl --install -d Ubuntu' as administrator; Windows asks for your permission too.")) {
                    log.error("To fix this, install a Linux distribution:");
                    printWslInstallManualInstructions();
                    throw new RuntimeException(SetupConsent.refusal(
                            "Cannot start Docker: no administrator privileges and no usable WSL2 Linux distribution.",
                            "run 'wsl --install -d Ubuntu' in a PowerShell opened as administrator."));
                }

                log.info("Installing Ubuntu in WSL. Opening the Windows elevation prompt...");
                int exitCode = WindowsElevation.runElevated("wsl --install -d Ubuntu", processes);

                if (exitCode == 0) {
                    log.info("Ubuntu WSL installation started successfully.");
                    log.info("Please complete the Ubuntu setup (create username/password) when prompted,");
                    log.info("then run your application again.");
                    throw new RuntimeException("WSL Ubuntu installed. Please complete setup and restart the application.");
                } else {
                    log.error("The elevation prompt was declined or the installation failed.");
                    log.error("You can install it manually:");
                    printWslInstallManualInstructions();
                    throw new RuntimeException("Cannot start Docker: WSL Ubuntu installation failed. See instructions above.");
                }
            }
        }
    }

    /**
     * The name ends up in commands run as root and in a sudo rule, where {@code ALL} means everybody,
     * and {@code wsl} mixes its own warnings into the output. So only a plain name is accepted.
     */
    private String requireWslUser(String manualSteps) throws IOException {
        String user = runWslCommand("whoami", 5);
        if ("ALL".equals(user) || !LINUX_USER_NAME.matcher(user).matches()) {
            throw new IOException("docker-java cannot set this up for the WSL user name '" + user
                    + "'. Do it yourself: in 'wsl -d " + wslDistro + "' run " + manualSteps);
        }
        return user;
    }

    private static String quoteForBash(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }

    boolean selectWsl2() {
        usingWsl2 = isWsl2Available();
        log.debug("WSL2 availability check result: {}", usingWsl2);
        return usingWsl2;
    }

    void pause(long milliseconds) throws InterruptedException {
        Thread.sleep(milliseconds);
    }

    long daemonTimeoutMillis() {
        return TimeUnit.SECONDS.toMillis(60);
    }

    int preferredPort() {
        return FIRST_OWN_PORT + Math.floorMod(instanceId.hashCode(), OWN_PORTS);
    }

    boolean isFreeOnWindows(int port) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * @return what the Docker on this port says about itself, empty when no Docker answers
     */
    String readInfo(int port) {
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL("http://localhost:" + port + "/info").openConnection(Proxy.NO_PROXY);
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(10000);
            try (InputStream info = connection.getInputStream()) {
                return new String(readAllBytes(info), StandardCharsets.UTF_8);
            } finally {
                connection.disconnect();
            }
        } catch (IOException e) {
            log.debug("No Docker answers on port {}: {}", port, e.getMessage());
            return "";
        }
    }

    boolean isPortOpen(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void printWslInstallManualInstructions() {
        log.error("  1) Open PowerShell as Administrator (one-time setup)");
        log.error("  2) Run: wsl --install -d Ubuntu");
        log.error("  3) Complete the Ubuntu setup (create username/password)");
        log.error("  4) Try running your application again");
    }

    private void startNativeDocker() throws IOException, InterruptedException {
        ensureInstalled();
        createInstanceDirectories();

        ProcessBuilder pb = new ProcessBuilder(
                DOCKER_PATH.toString(),
                "-H", "npipe://" + dockerPipePath.toString().replace("\\", "/"),
                "--data-root", dataDir.toString(),
                "--exec-root", execDir.toString(),
                "--pidfile", instanceDir.resolve("docker.pid").toString()
        );
        
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        dockerProcess = pb.start();

        boolean started = false;
        try {
            started = waitForPipe();
        } finally {
            if (!started) {
                dockerProcess.destroy();
                dockerProcess = null;
            }
        }
        if (!started) {
            throw new RuntimeException("Docker daemon failed to create named pipe in time.");
        }
        
        log.info("Docker daemon started (instance: {}, pipe: {})", instanceId, pipeName);
    }

    private int dockerPort;
    private boolean usingExistingDaemon = false;
    private static final Object EXISTING_DAEMON_LOCK = new Object();
    private static HeldProcess forwarder;
    /** Why the installed Docker cannot be used, null when nobody agreed to use it. */
    private String forwarderProblem;
    private static final Set<WindowsDockerProvider> FORWARDER_USERS = new HashSet<>();
    
    private void startWsl2Docker() throws IOException, InterruptedException {
        ensureInstalled();
        
        boolean isRestart = wslInstanceDirectory != null;
        boolean started = false;
        try {
            stopWithTheProgram();
            usingExistingDaemon = tryConnectToExistingDaemon();
            if (!usingExistingDaemon) {
                String dockerds = runWslCommand(LIST_DOCKERDS, 10);
                refuseBesideRunningDocker(dockerds);
                if (forwarderProblem != null) {
                    log.info("Not using the Docker installed in WSL ({}): {}", wslDistro, forwarderProblem);
                }
                if (!isRestart) {
                    warnAboutSharedNetwork();
                }
                startOwnWslDaemon(dockerds.endsWith("status 0"));
            }
            started = true;
        } finally {
            if (!started && isRestart) {
                endOwnWslDaemon();
            } else if (!started) {
                stopOwnWslDaemon();
                forgetExitHook();
            }
        }
    }

    /**
     * All dockerds of WSL share the bridge docker0 and the DOCKER chain of iptables, and a second one
     * rewrites both, which cuts the containers of the first off the network until it is restarted.
     */
    private void refuseBesideRunningDocker(String dockerds) {
        if (NO_FOREIGN_DOCKERD.matcher(dockerds).matches()) {
            return;
        }
        if (dockerds.endsWith("status 127")) {
            throw new RuntimeException("Cannot start Docker: docker-java cannot tell whether a Docker runs in WSL (" + wslDistro
                    + "), since pgrep is missing there. Install the package procps.");
        }
        String problem = "Cannot start Docker: a Docker runs in WSL (" + wslDistro + "), or docker-java cannot tell whether one does,"
                + " and a daemon of its own beside it would cut the containers of that Docker off the network.";
        if (forwarderProblem != null) {
            throw new RuntimeException(problem + " docker-java cannot use that Docker either: " + forwarderProblem);
        }
        throw new RuntimeException(SetupConsent.refusal(problem + " docker-java can use that Docker instead.",
                "stop that Docker with " + howToStopRunningDocker()));
    }

    private String howToStopRunningDocker() {
        boolean isRootless = !runWslCommand("pgrep -x dockerd >/dev/null && ! pgrep -u 0 -x dockerd >/dev/null && echo rootless", 5).isEmpty();
        return "'wsl -d " + wslDistro + (isRootless ? " -- systemctl --user stop docker'."
                : " -u root -- systemctl stop docker.service docker.socket'.");
    }

    private void warnAboutSharedNetwork() {
        if (!runWslCommand("test -e /sys/class/net/docker0 && echo yes", 5).isEmpty()) {
            log.warn("The network docker0 exists in WSL already, and all distributions share it. If another docker-java program"
                    + " or a Docker in another distribution runs, its containers can now lose their network until it is restarted.");
        }
    }

    private void startOwnWslDaemon(boolean isBesideAnother) throws IOException, InterruptedException {
        String wslHome = runWslCommand("echo $HOME", 5);
        if (wslHome.isEmpty()) {
            wslHome = "/home/" + runWslCommand("whoami", 5);
        }
        log.debug("WSL home directory: {}", wslHome);
        
        String wslBase = getWslBaseDirectory();
        String directory = wslHome + "/" + wslBase + "/instances/" + instanceId;
        if (!checkPasswordlessSudo()) {
            if (!consent.isGiven("Starting a Docker daemon in WSL (" + wslDistro + ") needs a sudo rule.\n" +
                    "This adds the rule " + DOCKERD_SUDO_RULE_FILE + ", with which your WSL user runs dockerd as root without\n" +
                    "a password. That amounts to root for this user. The daemon then listens on a TCP port of\n" +
                    "127.0.0.1 without a password, so every program and user on this computer can control it.")) {
                log.error("Starting dockerd requires root privileges.");
                printDockerdSudoManualInstructions();
                throw new RuntimeException(SetupConsent.refusal("Cannot start Docker in WSL2: dockerd requires root.",
                        "in 'wsl -d " + wslDistro + "' run " + DOCKERD_SUDO_RULE_COMMAND));
            }
            addDockerdSudoRule();
        }
        
        log.debug("Passwordless sudo for dockerd is available");
        
        String isolationFlags = "";
        if (isBesideAnother) {
            int subnetId = 18 + Math.abs(instanceId.hashCode() % 14);
            log.info("Another Docker daemon detected, using isolated subnet 172.{}.0.0/16", subnetId);
            isolationFlags = " --bip=172." + subnetId + ".0.1/16";
        }
        
        String mkdirResult = runWslCommand("mkdir -p " + quoteForBash(directory + "/data") + " " + quoteForBash(directory + "/exec") + " && echo ok", 10);
        log.debug("mkdir result: {}", mkdirResult);
        wslInstanceDirectory = directory;
        
        Set<Integer> lostPorts = new HashSet<>();
        for (int attempt = 0; attempt < PORT_ATTEMPTS; attempt++) {
            dockerPort = chooseFreePort(lostPorts);
            log.info("Starting Docker daemon in WSL2 (instance: {}, distro: {}, port: {})...", instanceId, wslDistro, dockerPort);
            launchOwnWslDaemon(isolationFlags);
            if (isOwnDaemonAnswering()) {
                log.info("Docker daemon started in WSL2 (instance: {}, port: {})", instanceId, dockerPort);
                return;
            }
            log.info("Another program took port {} first, trying the next free one", dockerPort);
            lostPorts.add(dockerPort);
            endOwnWslDaemon();
        }
        throw new RuntimeException("Docker daemon in WSL2 failed to start: other programs took its port " + PORT_ATTEMPTS + " times.");
    }

    /**
     * Another program can still take the port before the daemon does, which {@link #isOwnDaemonAnswering()} notices.
     */
    private int chooseFreePort(Set<Integer> lostPorts) {
        String listeners = runWslCommand("ss -tlnH 2>/dev/null", 5) + "\n";
        int first = preferredPort() - FIRST_OWN_PORT;
        for (int offset = 0; offset < OWN_PORTS; offset++) {
            int port = FIRST_OWN_PORT + (first + offset) % OWN_PORTS;
            if (!lostPorts.contains(port) && !listeners.contains(":" + port + " ") && isFreeOnWindows(port)) {
                return port;
            }
        }
        throw new RuntimeException("Docker daemon in WSL2 failed to start: no port from " + FIRST_OWN_PORT + " to "
                + (FIRST_OWN_PORT + OWN_PORTS - 1) + " is free.");
    }

    private String wslLogFile() {
        return "/tmp/docker-java-" + instanceId + ".log";
    }

    private void launchOwnWslDaemon(String isolationFlags) throws IOException {
        String dockerdCommand = String.format("sudo -n dockerd -H tcp://127.0.0.1:%d --data-root %s --exec-root %s --pidfile %s%s",
                dockerPort, quoteForBash(wslInstanceDirectory + "/data"), quoteForBash(wslInstanceDirectory + "/exec"),
                quoteForBash(wslInstanceDirectory + "/docker.pid"), isolationFlags);
        log.debug("Docker command: {}", dockerdCommand);
        
        runWslCommand("rm -f " + wslLogFile(), 5);
        wslDaemonGuard = HeldProcess.start(processes, "wsl", "-d", wslDistro, "-u", "root", "-e", "bash", "-c",
                "trap : HUP INT TERM; read -r && exit; " + endDaemonOnceItRuns());
        wslDaemon = HeldProcess.start(processes, "wsl", "-d", wslDistro, "--", "bash", "-c",
                "echo 'Starting dockerd...' >> " + wslLogFile() + " && " + dockerdCommand + " >> " + wslLogFile() + " 2>&1");
    }

    /**
     * @return false when another program has the port
     */
    private boolean isOwnDaemonAnswering() throws InterruptedException {
        long deadline = System.currentTimeMillis() + daemonTimeoutMillis();
        while (System.currentTimeMillis() < deadline) {
            pause(500);
            String info = readInfo(dockerPort);
            if (info.contains("/instances/" + instanceId + "/data")) {
                return true;
            }
            if (!info.isEmpty()) {
                return false;
            }
            if (!wslDaemon.isAlive()) {
                String daemonLog = runWslCommand("cat " + wslLogFile() + " 2>/dev/null", 5);
                if (daemonLog.contains("address already in use")) {
                    return false;
                }
                log.error("dockerd ended. Output: {}\nLog:\n{}", wslDaemon.latestOutput(), daemonLog);
                throw new RuntimeException("dockerd failed to start. Check logs above.");
            }
        }
        throw new RuntimeException(explainSilentDaemon());
    }

    private String explainSilentDaemon() {
        String portCheck = runWslCommand("ss -tlnp 2>/dev/null | grep ':" + dockerPort + " ' || echo 'port not found'", 5);
        log.error("Docker daemon does not answer. Port {} in WSL: {}", dockerPort, portCheck);
        log.error("Docker daemon log:\n{}", runWslCommand("cat " + wslLogFile() + " 2>/dev/null", 5));
        
        String dockerds = runWslCommand("pgrep -a -x dockerd || echo '(none)'", 5);
        log.error("dockerd processes in WSL:\n{}", dockerds);
        return portCheck.contains("LISTEN") && !isPortOpen("localhost", dockerPort) ? unreachableFromWindows()
                : "Docker daemon in WSL2 failed to start. See logs above for details.";
    }

    private String unreachableFromWindows() {
        return "The Docker daemon in WSL2 runs on 127.0.0.1:" + dockerPort + ", but Windows does not reach it on localhost."
                + " This happens when localhostForwarding is off. Set localhostForwarding=true below [wsl2] in "
                + "%UserProfile%\\.wslconfig, then run 'wsl --shutdown' and start your program again.";
    }

    private void addDockerdSudoRule() throws IOException {
        log.info("Configuring passwordless sudo for dockerd in WSL ({})...", wslDistro);
        String rule = requireWslUser(DOCKERD_SUDO_RULE_COMMAND) + " ALL=(ALL) NOPASSWD: /usr/bin/dockerd";
        String result = runWslCommandAsRoot(writeUnlessForeign(rule, DOCKERD_SUDO_RULE_FILE), 10);
        log.debug("Sudoers configuration result: {}", result);

        if (result.contains("foreign")) {
            throw new RuntimeException("Cannot start Docker in WSL2: " + DOCKERD_SUDO_RULE_FILE + " already exists with other"
                    + " content and was left as it is. Add the rule yourself: in 'wsl -d " + wslDistro + "' run "
                    + DOCKERD_SUDO_RULE_COMMAND);
        }
        if (!checkPasswordlessSudo()) {
            log.error("Automatic sudoers configuration failed. Please configure manually.");
            printDockerdSudoManualInstructions();
            throw new RuntimeException("Cannot start Docker in WSL2: failed to configure passwordless sudo for dockerd.");
        }
        log.info("Passwordless sudo for dockerd configured successfully.");
    }

    /**
     * @implNote Without double quotes, which a Java process on Windows does not pass on intact.
     */
    private static String writeUnlessForeign(String line, String file) {
        return String.format("if [ -e %2$s ] && ! echo '%1$s' | cmp -s - %2$s; then echo foreign; "
                + "else echo '%1$s' > %2$s && chmod 440 %2$s; fi", line, file);
    }

    private void printDockerdSudoManualInstructions() {
        log.error("Please run this ONE-TIME setup in WSL ({}):", wslDistro);
        log.error("");
        log.error("  # Allow passwordless sudo for dockerd");
        log.error("  {}", DOCKERD_SUDO_RULE_COMMAND);
        log.error("");
    }
    
    /**
     * Try to connect to the Docker daemon installed in WSL2, starting its service if needed and
     * forwarding a TCP port to it. All of it runs as root, so all of it is asked for in one question.
     * Uses synchronization to prevent race conditions when multiple threads call this.
     */
    private boolean tryConnectToExistingDaemon() throws InterruptedException {
        synchronized (EXISTING_DAEMON_LOCK) {
            if (forwarder != null && forwarder.isAlive()) {
                useForwarder();
                log.info("Using existing Docker daemon connection on port {}", dockerPort);
                return true;
            }
            if (isInstalledDockerOnPort()) {
                dockerPort = FORWARDED_PORT;
                return true;
            }
            boolean socatInstalled = isSocatInstalled();
            if (!consent.isGiven(forwarderQuestion(socatInstalled))) {
                forwarderProblem = null;
                log.warn("Not using the Docker installed in WSL ({}), since nobody agreed to it. A separate daemon is used if it does not run,"
                        + " in which that Docker's images and containers are not visible. {} to use it.",
                        wslDistro, SetupConsent.howToAllow());
                return false;
            }
            if ((socatInstalled || installSocat()) && openForwarder()) {
                useForwarder();
                log.info("Connected to the Docker installed in WSL2 at localhost:{}", dockerPort);
                return true;
            }
            return false;
        }
    }

    /**
     * A Docker can be set up to listen on the port itself, and then nothing has to be changed to use it.
     */
    private boolean isInstalledDockerOnPort() {
        String info = readInfo(FORWARDED_PORT);
        String id = textIn(info, "ID");
        if (id.isEmpty() || textIn(info, "ServerVersion").isEmpty()) {
            return false;
        }
        String installedId = runWslCommand(INSTALLED_DOCKER_ID, 10);
        if (!installedId.equals(id) && !installedId.equals(UNREADABLE)) {
            return false;
        }
        log.info("Using the Docker that listens on port {} itself: {}, version {}, data in {}{}", FORWARDED_PORT, textIn(info, "Name"),
                textIn(info, "ServerVersion"), textIn(info, "DockerRootDir"), installedId.equals(id) ? ""
                        : ". Whether it is the one installed in WSL (" + wslDistro + ") cannot be read without root");
        return true;
    }

    private static String textIn(String json, String key) {
        try {
            JsonObject object = new Gson().fromJson(json, JsonObject.class);
            return object != null && object.has(key) ? object.get(key).getAsString() : "";
        } catch (JsonParseException | IllegalStateException | UnsupportedOperationException e) {
            return "";
        }
    }

    private String forwarderQuestion(boolean socatInstalled) {
        return "docker-java can use the Docker that is installed in WSL (" + wslDistro + ").\n" +
                "For that it does the following as root inside WSL:\n" +
                "- starts the Docker service if it is not running, which keeps running afterwards\n" +
                (socatInstalled ? "" : "- installs the socat package\n") +
                "- ends a socat forwarder that is already on port " + FORWARDED_PORT + "\n" +
                "- opens port " + FORWARDED_PORT + " on 127.0.0.1 with socat until the provider is stopped or the program ends\n" +
                "The port has no password. Every program and user on this computer can control Docker through it,\n" +
                "which amounts to root inside WSL. Without a yes a separate daemon is started instead,\n" +
                "or the start fails if that Docker is running, since the two would disturb each other.";
    }

    private void useForwarder() {
        dockerPort = FORWARDED_PORT;
        FORWARDER_USERS.add(this);
    }

    private void startDockerService() {
        String result = runWslCommandAsRoot("service docker start 2>&1", 30);
        log.debug("Docker service start result: {}", result);
    }

    private boolean isSocatInstalled() {
        return !runWslCommand("command -v socat 2>/dev/null || echo ''", 5).isEmpty();
    }

    private boolean installSocat() {
        log.info("Installing socat for TCP forwarding...");
        String installResult = runWslCommandAsRoot("apt-get update -qq && apt-get install -y -qq socat 2>&1", 120);
        log.debug("socat install result: {}", installResult);
        if (isSocatInstalled()) {
            return true;
        }
        forwarderProblem = "socat is missing and could not be installed with apt-get. Install it in WSL with the package"
                + " manager of the distribution.";
        return false;
    }

    /**
     * @implNote The loopback address is enough: WSL2 forwards ports bound to localhost to Windows
     * ({@code localhostForwarding}, on by default in NAT mode) and shares 127.0.0.1 in mirrored mode.
     * See https://learn.microsoft.com/windows/wsl/wsl-config. Where a user switched that off,
     * neither this nor the library's own daemon is reachable, and the error of the latter says so.
     */
    private boolean openForwarder() throws InterruptedException {
        endForwardersOnPort();
        pause(1000);
        if (isPortOpen("localhost", FORWARDED_PORT)) {
            forwarderProblem = "port " + FORWARDED_PORT + " is taken. Free it: 'sudo ss -tlnp' in WSL and 'netstat -ano' on"
                    + " Windows show which program has it.";
            return false;
        }
        startDockerService();
        forwarderProblem = "it does not answer through port " + FORWARDED_PORT + ". 'service docker status' in WSL shows how it is.";
        boolean opened = false;
        try {
            forwarder = HeldProcess.start(processes, "wsl", "-d", wslDistro, "-u", "root", "-e", "bash", "-c", FORWARDER_COMMAND);
            opened = isForwarderAnswering();
            if (!opened) {
                log.info("The Docker installed in WSL2 is not reachable through port {}. Output: {}", FORWARDED_PORT, forwarder.latestOutput());
            }
        } catch (IOException e) {
            log.warn("Could not start the forwarder in WSL ({}): {}", wslDistro, e.getMessage());
        } finally {
            if (!opened) {
                closeForwarder();
            }
        }
        return opened;
    }

    private boolean isForwarderAnswering() throws InterruptedException {
        for (int attempt = 0; attempt < 10 && forwarder.isAlive(); attempt++) {
            pause(1000);
            if (testDockerConnection("localhost", FORWARDED_PORT)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Ends also the forwarder of another program, or one that an earlier version left, which the question says.
     *
     * @implNote The brackets keep the pattern from matching the command line that carries it.
     */
    private void endForwardersOnPort() {
        runWslCommandAsRoot("pkill -9 -f 'socat.*[:]" + FORWARDED_PORT + "'", 10);
    }

    private void closeForwarder() {
        evenIfInterrupted(() -> {
            if (forwarder != null) {
                forwarder.end();
                forwarder = null;
            }
        });
    }
    
    /**
     * Test Docker connection from Windows by attempting a TCP socket connection and HTTP request.
     */
    boolean testDockerConnection(String host, int port) {
        try {
            log.debug("Testing Docker connection to {}:{}...", host, port);
            
            java.net.Socket socket = new java.net.Socket();
            socket.connect(new java.net.InetSocketAddress(host, port), 3000);
            socket.close();
            log.debug("TCP socket connection successful to {}:{}", host, port);
            
            java.net.URL url = new java.net.URL("http://" + host + ":" + port + "/version");
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            int responseCode = conn.getResponseCode();
            conn.disconnect();
            
            if (responseCode == 200) {
                log.debug("Docker API responding at {}:{}", host, port);
                return true;
            }
            log.debug("Docker API returned HTTP {} at {}:{}", responseCode, host, port);
            return false;
        } catch (java.net.ConnectException e) {
            log.debug("Connection refused to {}:{}", host, port);
            return false;
        } catch (java.net.SocketTimeoutException e) {
            log.debug("Connection timeout to {}:{}", host, port);
            return false;
        } catch (IOException e) {
            log.debug("Connection test failed for {}:{} - {}: {}", host, port, e.getClass().getSimpleName(), e.getMessage());
            return false;
        }
    }
    
    /**
     * Check if passwordless sudo is available for dockerd.
     */
    private boolean checkPasswordlessSudo() {
        return "yes".equals(runWslCommand("sudo -n dockerd --version >/dev/null 2>&1 && echo yes || echo no", 10));
    }

    private String wslDistro = null;
    
    /**
     * @implNote {@code wsl -l} writes UTF-16 when it is too old to know WSL_UTF8, which {@link ProcessStarter} sets.
     */
    private static String decodeWslList(byte[] output) {
        boolean isUtf16 = new String(output, StandardCharsets.ISO_8859_1).indexOf('\0') >= 0;
        return new String(output, isUtf16 ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8);
    }

    private boolean isWsl2Available() {
        try {
            Process process = processes.start("wsl", "-l", "-v");
            
            byte[] outputBytes = readAllBytes(process.getInputStream());
            String output = withoutWslNotices(decodeWslList(outputBytes));
            
            int exitCode = process.waitFor();
            log.debug("WSL -l -v exit code: {}, output: {}", exitCode, output.trim());
            
            if (exitCode != 0) {
                log.debug("WSL not installed or not working");
                return false;
            }
            
            String[] lines = output.split("\n");
            String defaultDistro = null;
            String usableDistro = null;
            
            for (String line : lines) {
                line = line.trim();
                if (line.isEmpty() || line.contains("NAME") || line.contains("---")) {
                    continue;
                }
                
                if (!line.endsWith(" 2")) {
                    continue;
                }
                
                boolean isDefault = line.startsWith("*");
                String distroName = line.replace("*", "").trim().split("\\s+")[0];
                
                if (distroName.toLowerCase().startsWith("docker-desktop")) {
                    log.debug("Skipping Docker Desktop distro: {}", distroName);
                    if (isDefault) {
                        defaultDistro = distroName;
                    }
                    continue;
                }
                
                if (usableDistro == null || isDefault) {
                    usableDistro = distroName;
                    log.debug("Found usable WSL2 distro: {} (default: {})", distroName, isDefault);
                }
            }
            
            if (usableDistro != null) {
                wslDistro = usableDistro;
                log.info("Using WSL2 distro: {}", wslDistro);
                
                Process testProcess = processes.start("wsl", "-d", wslDistro, "-e", "bash", "-c", "echo test");
                readAllBytes(testProcess.getInputStream());
                int testExitCode = testProcess.waitFor();
                
                if (testExitCode == 0) {
                    return true;
                } else {
                    log.warn("WSL2 distro {} does not have bash available", wslDistro);
                    wslDistro = null;
                }
            }
            
            if (defaultDistro != null && defaultDistro.toLowerCase().startsWith("docker-desktop")) {
                log.warn("Only Docker Desktop WSL distros found. These cannot be used to run dockerd.");
                log.warn("Install a Linux distro with: wsl --install -d Ubuntu");
            }
            
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException e) {
            log.debug("WSL check failed with exception: {}", e.getMessage());
            return false;
        }
    }

    
    @Override
    public String getDockerHost() {
        if (usingWsl2) {
            return "tcp://localhost:" + dockerPort;
        } else {
            return "npipe://" + dockerPipePath.toString().replace("\\", "/");
        }
    }

    @Override
    public DockerClient getClient() {
        if (this.dockerClient == null) {
            if (usingWsl2) {
                    this.dockerClient = DockerClient.builder()
                        .withHost("tcp://localhost:" + dockerPort)
                        .build();
            } else {
                this.dockerClient = DockerClient.builder()
                        .withHost("npipe://" + dockerPipePath.toString().replace("\\", "/"))
                        .build();
            }
        }
        return this.dockerClient;
    }

    @Override
    public void stop() {
        log.info("Stopping Docker daemon (instance: {})...", instanceId);
        
        forgetExitHook();
        dockerClient = null;
        stopOwnWslDaemon();
        if (usingExistingDaemon) {
            synchronized (EXISTING_DAEMON_LOCK) {
                FORWARDER_USERS.remove(this);
                if (FORWARDER_USERS.isEmpty()) {
                    closeForwarder();
                }
            }
            usingExistingDaemon = false;
            return;
        }
        
        if (dockerProcess != null) {
            dockerProcess.destroy();
            try {
                dockerProcess.waitFor(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                dockerProcess.destroyForcibly();
            }
        }
        
        cleanupInstanceDirectory();
    }

    private void stopOwnWslDaemon() {
        endOwnWslDaemon();
        evenIfInterrupted(this::removeWslInstanceDirectory);
    }

    private void endOwnWslDaemon() {
        evenIfInterrupted(() -> {
            boolean ended = false;
            if (wslDaemon != null) {
                runWslCommandAsRoot(wslDaemon.isAlive() ? endDaemonOnceItRuns() : endDaemon(), 15);
                ended = wslDaemon.end();
                wslDaemon = null;
            }
            if (wslDaemonGuard != null) {
                if (ended) {
                    wslDaemonGuard.dismiss();
                } else {
                    wslDaemonGuard.end();
                }
                wslDaemonGuard = null;
            }
        });
    }

    /**
     * Matches the dockerd of this instance and nothing else: not the one of another program on the same
     * port, and neither the shell nor the sudo that carry its command line. A sudo that is signalled too
     * passes the signal on, and dockerd leaves its containers running at the third one.
     */
    private String daemonPattern() {
        return "'^dockerd .*/instances/" + instanceId + "/'";
    }

    private String endDaemon() {
        return "pkill -f " + daemonPattern();
    }

    /**
     * Waits for a dockerd that is just being started, and signals it once.
     */
    private String endDaemonOnceItRuns() {
        return "for n in 1 2 3 4 5 6 7 8 9 10; do " + endDaemon() + " && break; sleep 1; done";
    }

    /**
     * Needs root, since dockerd made most of what is in there, and keeps everything while the daemon runs
     * or anything is mounted there.
     */
    private void removeWslInstanceDirectory() {
        String directory = wslInstanceDirectory;
        wslInstanceDirectory = null;
        if (directory == null) {
            return;
        }
        if (!isInstanceDirectory(directory, instanceId)) {
            log.warn("Not removing the unexpected directory {} in WSL ({})", directory, wslDistro);
            return;
        }
        String result = runWslCommandAsRoot(removeUnlessInUse(directory), 120);
        if (result.startsWith(KEPT)) {
            log.warn("Not removing {} in WSL ({}), {}. Run 'wsl --shutdown' before you delete it, since deleting it"
                    + " while something is mounted there deletes the files of that mount.", directory, wslDistro, result);
        } else if (!result.isEmpty()) {
            log.warn("Could not remove all of {} in WSL ({}): {}", directory, wslDistro, result);
        }
    }

    /**
     * A volume can be a folder of the user that is mounted below the directory, and it stays mounted when
     * dockerd ends before its containers. {@code rm --one-file-system} enters it when it is on the same disk,
     * so the list of mounts decides. The umount is for the data directory, which a dockerd that ended while
     * it started leaves mounted on itself; it fails while anything is mounted below.
     *
     * @implNote Without double quotes, which a Java process on Windows does not pass on intact. The empty IFS
     * and {@code set -f} keep the unquoted variables whole instead. As a format, {@code printf} decodes the
     * octal escapes of the list, such as {@code \040} for a space; {@code %b} would take a digit that follows.
     */
    private String removeUnlessInUse(String directory) {
        String isRunning = "pgrep -f " + daemonPattern() + " >/dev/null";
        String keep = "echo " + KEPT;
        return "for n in 1 2 3 4 5; do " + isRunning + " || break; sleep 1; done; "
                + "if " + isRunning + "; then " + keep + " its dockerd still runs; exit; fi; "
                + "set -f; IFS=; directory=" + quoteForBash(directory) + "; umount $directory/data 2>/dev/null; "
                + "resolved=$(realpath -e -- $directory 2>/dev/null) || { " + keep + " its path cannot be resolved; exit; }; "
                + "count=0; while IFS=' ' read -r device point rest || [ ${#device} -gt 0 ]; do "
                + "count=$((count+1)); printf -v point ${point//%/%%}/; "
                + "if [ ${point:0:${#resolved}+1} = $resolved/ ]; then " + keep + " this is mounted: $point; exit; fi; "
                + "done 2>/dev/null </proc/self/mounts; "
                + "if [ $count -eq 0 ]; then " + keep + " the mounts cannot be read; exit; fi; "
                + "rm -rf --one-file-system -- " + quoteForBash(directory) + " " + wslLogFile();
    }

    static boolean isInstanceDirectory(String directory, String instanceId) {
        return directory.startsWith("/") && directory.endsWith("/instances/" + instanceId)
                && !Arrays.asList(directory.split("/")).contains("..");
    }

    private void stopWithTheProgram() {
        if (exitHook == null) {
            exitHook = new Thread(this::stop, "docker-java-stop-" + instanceId);
            addExitHook(exitHook);
        }
    }

    private void forgetExitHook() {
        if (exitHook != null) {
            removeExitHook(exitHook);
            exitHook = null;
        }
    }

    void addExitHook(Thread hook) {
        Runtime.getRuntime().addShutdownHook(hook);
    }

    void removeExitHook(Thread hook) {
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException e) {
            log.debug("The program ends already, its hooks stay");
        }
    }

    private void cleanupInstanceDirectory() {
        try {
            if (Files.exists(instanceDir)) {
                try (java.util.stream.Stream<Path> walk = Files.walk(instanceDir)) {
                    walk.sorted(java.util.Comparator.reverseOrder())
                            .map(Path::toFile)
                            .forEach(File::delete);
                }
            }
        } catch (IOException e) {
            log.warn("Failed to clean up instance directory: {}", e.getMessage());
        }
    }

    @SuppressWarnings("BusyWait")
    private boolean waitForPipe() throws InterruptedException {
        log.debug("Waiting for Docker pipe at {}...", dockerPipePath);
        long timeoutMillis = TimeUnit.SECONDS.toMillis(30);
        long startTime = System.currentTimeMillis();
        while (System.currentTimeMillis() - startTime < timeoutMillis) {
            if (Files.exists(dockerPipePath)) {
                log.debug("Docker pipe found");
                return true;
            }
            Thread.sleep(500);
        }
        log.error("Timed out waiting for Docker pipe");
        return false;
    }
}
