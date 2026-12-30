package io.github.intisy.docker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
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
 * provider started with {@code pkill} as root.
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
    private static final String DOCKER_INSTALL_COMMANDS =
            "'curl -fsSL https://get.docker.com | sh' and 'sudo usermod -aG docker $USER'";
    private static final int FORWARDED_PORT = 2375;
    private static final Pattern LINUX_USER_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");

    private final String instanceId;
    
    private final Path instanceDir;
    private final String pipeName;
    private final Path dockerPipePath;
    private final Path dataDir;
    private final Path execDir;

    private DockerClient dockerClient;
    private Process dockerProcess;
    private boolean usingWsl2 = false;
    private String wslSocketPath;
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
     * Run a command in WSL as the root user (using {@code wsl -u root}).
     * This avoids the need for sudo/passwordless-sudo configuration.
     *
     * @param command        Shell command to execute
     * @param timeoutSeconds Maximum seconds to wait
     * @return Combined stdout/stderr output, trimmed
     */
    private String runWslCommandAsRoot(String command, int timeoutSeconds) {
        try {
            Process process = processes.start("wsl", "-d", wslDistro, "-u", "root", "-e", "bash", "-c", command);

            StringBuilder output = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        output.append(line).append("\n");
                    }
                } catch (IOException e) {
                    log.debug("Error reading process output: {}", e.getMessage());
                }
            });
            reader.start();

            boolean completed = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            reader.join(1000);

            if (!completed) {
                process.destroyForcibly();
                log.warn("WSL root command timed out after {} seconds", timeoutSeconds);
            }

            return withoutWslNotices(output.toString());
        } catch (IOException | InterruptedException e) {
            log.debug("WSL root command failed: {}", e.getMessage());
            return "";
        }
    }

    /**
     * @implNote wsl.exe writes its own notices, such as a drive it could not mount, between the output
     * of the command.
     */
    private static String withoutWslNotices(String output) {
        return Arrays.stream(output.split("\\R")).filter(line -> !line.startsWith("wsl: "))
                .collect(Collectors.joining("\n")).trim();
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
        
        try {
            Process checkProcess = processes.start("wsl", "-d", wslDistro, "-e", "bash", "-c", "command -v dockerd");
            byte[] output = readAllBytes(checkProcess.getInputStream());
            int exitCode = checkProcess.waitFor();
            
            String dockerd = withoutWslNotices(new String(output));
            log.debug("dockerd check exit code: {}, output: {}", exitCode, dockerd);
            
            if (exitCode != 0 || dockerd.isEmpty()) {
                log.info("Docker not found in WSL2");
                installDockerInWsl2();
            } else {
                log.info("Docker is already installed in WSL2 at: {}", dockerd);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while checking WSL2 Docker installation", e);
        }
    }

    public boolean isNvidiaContainerToolkitInstalled() {
        if (!usingWsl2 || wslDistro == null) {
            return false;
        }
        
        String result = runWslCommand("command -v nvidia-container-toolkit && echo installed || echo missing", false, 5);
        return result.contains("installed");
    }

    public boolean isNvidiaGpuAvailable() {
        if (!usingWsl2 || wslDistro == null) {
            return false;
        }
        
        String result = runWslCommand("nvidia-smi --query-gpu=name --format=csv,noheader 2>/dev/null | head -1", false, 10);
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

            Process verifyProcess = processes.start("wsl", "-d", wslDistro, "-e", "bash", "-c", "command -v dockerd");
            byte[] verifyOutput = readAllBytes(verifyProcess.getInputStream());
            try {
                verifyProcess.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while verifying Docker installation", e);
            }
            String verifyStr = withoutWslNotices(new String(verifyOutput));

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
        String user = runWslCommand("whoami", false, 5);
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

        if (!waitForPipe()) {
            throw new RuntimeException("Docker daemon failed to create named pipe in time.");
        }
        
        log.info("Docker daemon started (instance: {}, pipe: {})", instanceId, pipeName);
    }

    private int dockerPort;
    private boolean usingExistingDaemon = false;
    private static final Object EXISTING_DAEMON_LOCK = new Object();
    private static volatile boolean existingDaemonSetup = false;
    private static Process forwarderProcess;
    
    private void startWsl2Docker() throws IOException, InterruptedException {
        ensureInstalled();
        
        if (tryConnectToExistingDaemon()) {
            log.info("Connected to existing Docker daemon in WSL2");
            usingExistingDaemon = true;
            return;
        }
        
        dockerPort = 2375 + Math.abs(instanceId.hashCode() % 1000);
        wslSocketPath = "tcp://127.0.0.1:" + dockerPort;
        String wslLogFile = "/tmp/docker-java-" + instanceId + ".log";
        
        String wslHome = runWslCommand("echo $HOME", false, 5);
        if (wslHome.isEmpty()) {
            wslHome = "/home/" + runWslCommand("whoami", false, 5);
        }
        log.debug("WSL home directory: {}", wslHome);
        
        String wslBase = getWslBaseDirectory();
        String wslBaseDir = wslHome + "/" + wslBase + "/instances/" + instanceId;
        String wslDataDir = wslBaseDir + "/data";
        String wslExecDir = wslBaseDir + "/exec";
        String wslPidFile = wslBaseDir + "/docker.pid";
        
        log.debug("Creating directories in WSL2 (distro: {})...", wslDistro);
        String mkdirResult = runWslCommand("mkdir -p " + quoteForBash(wslDataDir) + " " + quoteForBash(wslExecDir) + " && echo ok", false, 10);
        log.debug("mkdir result: {}", mkdirResult);
        
        runWslCommand("rm -f " + wslSocketPath, false, 5);
        
        String existingDocker = runWslCommand("pgrep -f 'dockerd' 2>/dev/null", false, 5);
        if (!existingDocker.isEmpty()) {
            log.warn("Another dockerd process may be running (PIDs: {}). This might cause conflicts.", existingDocker.replace("\n", ", "));
        }
        
        log.info("Starting Docker daemon in WSL2 (instance: {}, distro: {})...", instanceId, wslDistro);
        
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
        
        String existingDockerds = runWslCommand("pgrep -x dockerd 2>/dev/null | wc -l", false, 5).trim();
        boolean otherDockerdRunning = !"0".equals(existingDockerds) && !existingDockerds.isEmpty();
        
        String isolationFlags = "";
        if (otherDockerdRunning) {
            int subnetId = 18 + Math.abs(instanceId.hashCode() % 14);
            log.info("Another Docker daemon detected, using isolated subnet 172.{}.0.0/16", subnetId);
            isolationFlags = " --bip=172." + subnetId + ".0.1/16";
        }
        
        log.debug("Starting dockerd directly...");
        
        String dockerdCmd = String.format(
                "sudo -n dockerd -H %s --data-root %s --exec-root %s --pidfile %s%s",
                wslSocketPath, quoteForBash(wslDataDir), quoteForBash(wslExecDir), quoteForBash(wslPidFile), isolationFlags);
        
        log.debug("Docker command: {}", dockerdCmd);
        
        String versionCheck = runWslCommand("sudo -n dockerd --version 2>&1", false, 10);
        log.debug("dockerd version check: {}", versionCheck);
        
        runWslCommand("rm -f " + wslLogFile, false, 5);
        
        log.debug("Executing dockerd command...");
        dockerProcess = processes.start(
                "wsl", "-d", wslDistro, "--", "bash", "-c",
                "echo 'Starting dockerd...' >> " + wslLogFile + " && " +
                dockerdCmd + " >> " + wslLogFile + " 2>&1"
        );
        
        pause(8000);
        
        if (!dockerProcess.isAlive()) {
            byte[] output = readAllBytes(dockerProcess.getInputStream());
            String outputStr = new String(output).trim();
            log.error("WSL process died. Output: {}", outputStr.isEmpty() ? "(empty)" : outputStr);
            
            String logContent = runWslCommand("cat " + wslLogFile + " 2>/dev/null || echo '(no log)'", false, 5);
            log.error("Log file contents:\n{}", logContent);
            
            throw new RuntimeException("dockerd failed to start. Check logs above.");
        }
        
        String dockerdCheck = runWslCommand("pgrep -x dockerd && echo 'running' || echo 'not running'", false, 5);
        log.debug("dockerd process check: {}", dockerdCheck.trim());
        
        String earlyLog = runWslCommand("cat " + wslLogFile + " 2>/dev/null | head -20", false, 5);
        if (!earlyLog.isEmpty()) {
            log.debug("Early log output:\n{}", earlyLog);
        }
        
        String ourDockerd = runWslCommand("pgrep -af 'dockerd.*" + dockerPort + "' 2>/dev/null || echo 'not found'", false, 5);
        log.debug("Our dockerd process (by port {}): {}", dockerPort, ourDockerd.trim());
        
        log.debug("WSL process is alive, waiting for port {}...", dockerPort);

        if (!waitForWslSocket()) {
            String portCheck = runWslCommand("ss -tlnp 2>/dev/null | grep " + dockerPort + " || echo 'port not found'", false, 5);
            log.error("Port {} status after wait: {}", dockerPort, portCheck.trim());
            String logContent = runWslCommand("cat " + wslLogFile + " 2>/dev/null", false, 5);
            if (!logContent.isEmpty()) {
                log.error("Docker daemon log:\n{}", logContent);
            } else {
                log.error("Docker daemon log is empty.");
            }
            
            String dockerdPs = runWslCommand("ps aux | grep dockerd | grep -v grep || echo 'no dockerd process'", false, 5);
            log.error("dockerd processes in WSL:\n{}", dockerdPs);
            
            String psOutput = runWslCommand("pgrep -af 'dockerd.*" + dockerPort + "' 2>/dev/null || echo '(none with our port)'", false, 5);
            log.error("Our dockerd process: {}", psOutput);
            
            String allDockerds = runWslCommand("pgrep -af dockerd 2>/dev/null || echo '(none)'", false, 5);
            if (allDockerds.contains("-H fd://")) {
                log.error("");
                log.error("Docker Desktop's dockerd is running in WSL2.");
                log.error("Stop it with: wsl -d {} -- sudo systemctl stop docker", wslDistro);
            }
            
            stopWslDaemon();
            dockerProcess.destroyForcibly();
            if (portCheck.contains("LISTEN")) {
                throw new RuntimeException(unreachableFromWindows());
            }
            throw new RuntimeException("Docker daemon in WSL2 failed to start. See logs above for details.");
        }
        
        log.info("Docker daemon started in WSL2 (instance: {}, port: {})", instanceId, dockerPort);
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
    private boolean tryConnectToExistingDaemon() {
        synchronized (EXISTING_DAEMON_LOCK) {
            if (existingDaemonSetup) {
                useForwarder();
                log.info("Using existing Docker daemon connection on port {}", dockerPort);
                return true;
            }
            try {
                boolean serviceRuns = isDockerListening();
                boolean socatInstalled = isSocatInstalled();
                if (!consent.isGiven(forwarderQuestion(serviceRuns, socatInstalled))) {
                    log.warn("Not using the Docker installed in WSL ({}), since nobody agreed to it. A separate daemon is used,"
                            + " in which that Docker's images and containers are not visible. {} to use it.",
                            wslDistro, SetupConsent.howToAllow());
                    return false;
                }
                if ((serviceRuns || startDockerService()) && (socatInstalled || installSocat()) && openForwarder()) {
                    useForwarder();
                    existingDaemonSetup = true;
                    log.info("Connected to Docker daemon via TCP at localhost:{}", dockerPort);
                    return true;
                }
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private String forwarderQuestion(boolean serviceRuns, boolean socatInstalled) {
        return "docker-java can use the Docker that is installed in WSL (" + wslDistro + ").\n" +
                "For that it does the following as root inside WSL:\n" +
                (serviceRuns ? "" : "- starts the Docker service, which keeps running afterwards\n") +
                (socatInstalled ? "" : "- installs the socat package\n") +
                "- ends a socat forwarder that is already on port " + FORWARDED_PORT + "\n" +
                "- opens port " + FORWARDED_PORT + " on 127.0.0.1 with socat until the provider is stopped\n" +
                "The port has no password. Every program and user on this computer can control Docker through it,\n" +
                "which amounts to root inside WSL. Without a yes a separate daemon is started instead.";
    }

    private void useForwarder() {
        dockerPort = FORWARDED_PORT;
    }

    /**
     * @implNote The socket file outlives a stopped service, so the kernel's list of open sockets is asked.
     */
    private boolean isDockerListening() {
        return "yes".equals(runWslCommand(
                "grep -qE ' (/var)?/run/docker[.]sock$' /proc/net/unix && echo yes || echo no", false, 5));
    }

    private boolean startDockerService() throws InterruptedException {
        log.info("Docker daemon not running, attempting to start it...");
        String startResult = runWslCommandAsRoot("service docker start 2>&1", 30);
        log.debug("Docker service start result: {}", startResult);
        pause(3000);
        return isDockerListening();
    }

    private boolean isSocatInstalled() {
        return !runWslCommand("command -v socat 2>/dev/null || echo ''", false, 5).isEmpty();
    }

    private boolean installSocat() {
        log.info("Installing socat for TCP forwarding...");
        String installResult = runWslCommandAsRoot("apt-get update -qq && apt-get install -y -qq socat 2>&1", 120);
        log.debug("socat install result: {}", installResult);
        return isSocatInstalled();
    }

    /**
     * @implNote The loopback address is enough: WSL2 forwards ports bound to localhost to Windows
     * ({@code localhostForwarding}, on by default in NAT mode) and shares 127.0.0.1 in mirrored mode.
     * See https://learn.microsoft.com/windows/wsl/wsl-config. Where a user switched that off,
     * neither this nor the library's own daemon is reachable, and the error of the latter says so.
     */
    private boolean openForwarder() throws InterruptedException {
        closeForwarder();
        pause(1000);
        if (isPortOpen("localhost", FORWARDED_PORT)) {
            log.info("Another program listens on port {}, will use isolated daemon", FORWARDED_PORT);
            return false;
        }
        if (!startForwarder()) {
            return false;
        }
        pause(2000);
        if (testDockerConnection("localhost", FORWARDED_PORT)) {
            return true;
        }
        String socatLog = runWslCommand("tail -10 /tmp/socat-" + FORWARDED_PORT + ".log 2>/dev/null || echo '(no log)'", false, 5);
        log.info("Connection failed, socat log: {}", socatLog);
        closeForwarder();
        return false;
    }

    /**
     * @implNote The process is held like the one of the library's own daemon: what a finished WSL command
     * leaves in the background is ended with it.
     */
    private boolean startForwarder() {
        try {
            forwarderProcess = processes.start("wsl", "-d", wslDistro, "-u", "root", "-e", "bash", "-c", String.format(
                    "exec socat TCP-LISTEN:%1$d,bind=127.0.0.1,reuseaddr,fork UNIX-CONNECT:/var/run/docker.sock </dev/null >/tmp/socat-%1$d.log 2>&1",
                    FORWARDED_PORT));
            return true;
        } catch (IOException e) {
            log.warn("Could not start the forwarder in WSL ({}): {}", wslDistro, e.getMessage());
            return false;
        }
    }

    /**
     * @implNote The brackets keep the pattern from matching the command line that carries it.
     */
    private void closeForwarder() {
        runWslCommandAsRoot("pkill -9 -f 'socat.*[:]" + FORWARDED_PORT + "'", 10);
        if (forwarderProcess != null) {
            forwarderProcess.destroy();
            forwarderProcess = null;
        }
    }
    
    /**
     * Test Docker connection from Windows by attempting a TCP socket connection and HTTP request.
     */
    boolean testDockerConnection(String host, int port) {
        try {
            log.info("Testing Docker connection to {}:{}...", host, port);
            
            java.net.Socket socket = new java.net.Socket();
            socket.connect(new java.net.InetSocketAddress(host, port), 3000);
            socket.close();
            log.info("TCP socket connection successful to {}:{}", host, port);
            
            java.net.URL url = new java.net.URL("http://" + host + ":" + port + "/version");
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            int responseCode = conn.getResponseCode();
            conn.disconnect();
            
            if (responseCode == 200) {
                log.info("Docker API responding at {}:{}", host, port);
                return true;
            }
            log.info("Docker API returned HTTP {} at {}:{}", responseCode, host, port);
            return false;
        } catch (java.net.ConnectException e) {
            log.info("Connection refused to {}:{} - socat may not be forwarding correctly", host, port);
            return false;
        } catch (java.net.SocketTimeoutException e) {
            log.info("Connection timeout to {}:{}", host, port);
            return false;
        } catch (IOException e) {
            log.info("Connection test failed for {}:{} - {}: {}", host, port, e.getClass().getSimpleName(), e.getMessage());
            return false;
        }
    }
    
    /**
     * Check if passwordless sudo is available for dockerd.
     */
    private boolean checkPasswordlessSudo() {
        try {
            Process process = processes.start("wsl", "-d", wslDistro, "-e", "bash", "-c",
                    "sudo -n dockerd --version >/dev/null 2>&1 && echo yes || echo no");
            byte[] output = readAllBytes(process.getInputStream());
            boolean completed = process.waitFor(5, TimeUnit.SECONDS);
            
            if (!completed) {
                log.debug("sudo check timed out");
                return false;
            }
            
            String result = withoutWslNotices(new String(output));
            boolean hasPasswordlessSudo = "yes".equals(result);
            log.debug("Passwordless sudo for dockerd: {}", hasPasswordlessSudo);
            return hasPasswordlessSudo;
        } catch (IOException | InterruptedException e) {
            log.debug("Failed to check passwordless sudo: {}", e.getMessage());
            return false;
        }
    }
    
    private String runWslCommand(String command, boolean useSudo, int timeoutSeconds) {
        try {
            String fullCommand = useSudo ? "sudo " + command : command;
            Process process = processes.start("wsl", "-d", wslDistro, "-e", "bash", "-c", fullCommand);
            byte[] output = readAllBytes(process.getInputStream());
            process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            return withoutWslNotices(new String(output));
        } catch (IOException | InterruptedException e) {
            log.debug("WSL command failed: {}", e.getMessage());
            return "";
        }
    }

    private String wslDistro = null;
    
    /**
     * @implNote {@code wsl -l} writes UTF-16 unless the environment variable WSL_UTF8 is 1.
     */
    private static String decodeWslList(byte[] output) {
        boolean isUtf16 = new String(output, StandardCharsets.ISO_8859_1).indexOf('\0') >= 0;
        return new String(output, isUtf16 ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8);
    }

    private boolean isWsl2Available() {
        try {
            Process process = processes.start("wsl", "-l", "-v");
            
            byte[] outputBytes = readAllBytes(process.getInputStream());
            String output = decodeWslList(outputBytes);
            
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
        } catch (IOException | InterruptedException e) {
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
        
        if (usingExistingDaemon) {
            synchronized (EXISTING_DAEMON_LOCK) {
                closeForwarder();
                existingDaemonSetup = false;
            }
            usingExistingDaemon = false;
            log.info("Stopped socat TCP forwarder");
            return;
        }
        
        if (dockerProcess != null) {
            if (usingWsl2 && wslDistro != null) {
                stopWslDaemon();
            }
            
            dockerProcess.destroy();
            try {
                dockerProcess.waitFor(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                dockerProcess.destroyForcibly();
            }
        }
        
        cleanupInstanceDirectory();
    }

    void stopWslDaemon() {
        try {
            runWslCommandAsRoot("pkill -f 'dockerd.*" + dockerPort + "'", 5);
            processes.start("wsl", "-d", wslDistro, "-e", "bash", "-c",
                    "rm -rf ~/" + quoteForBash(getWslBaseDirectory() + "/instances/" + instanceId)).waitFor(5, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException e) {
            log.warn("Failed to stop WSL2 Docker daemon: {}", e.getMessage());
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

    private boolean waitForWslSocket() throws InterruptedException {
        log.debug("Waiting for Docker daemon on localhost:{}...", dockerPort);
        long deadline = System.currentTimeMillis() + daemonTimeoutMillis();
        while (System.currentTimeMillis() < deadline) {
            if (isPortOpen("localhost", dockerPort)) {
                return true;
            }
            pause(500);
        }
        log.error("Timed out waiting for Docker daemon on port {}", dockerPort);
        return false;
    }
}
