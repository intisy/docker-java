package io.github.intisy.docker;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.regex.Pattern;

/**
 * Abstract base class for platform-specific Docker providers.
 * Handles Docker daemon installation, startup, and provides a client for interacting with Docker.
 * <p>
 * Each provider instance is isolated and can run simultaneously with other instances.
 * Use {@link #getInstanceId()} to get the unique identifier for this instance.
 * <p>
 * The base directory for storing Docker data can be configured using {@link #setBaseDirectory(Path)}
 * before creating any providers. By default, it uses {@code ~/.docker-java/}.
 *
 * @author Finn Birich
 */
public abstract class DockerProvider {
    private static final Path DEFAULT_DOCKER_DIR = Paths.get(System.getProperty("user.home"), ".docker-java");
    private static final String DEFAULT_WSL_BASE = ".docker-java";
    private static final Pattern UNSAFE_IN_WSL_COMMAND = Pattern.compile("[\\p{Cntrl}\"\\\\$`]");
    
    private static Path baseDirectory = DEFAULT_DOCKER_DIR;
    private static String wslBaseDirectory = DEFAULT_WSL_BASE;
    
    /**
     * Set the base directory for storing Docker data and instances.
     * This must be called before creating any DockerProvider instances.
     * <p>
     * Example:
     * <pre>{@code
     * DockerProvider.setBaseDirectory(Paths.get("/custom/path/docker-java"));
     * DockerProvider provider = DockerProvider.get();
     * }</pre>
     *
     * @param path The base directory path
     */
    public static void setBaseDirectory(Path path) {
        baseDirectory = path;
    }
    
    /**
     * Get the current base directory for storing Docker data.
     *
     * @return The base directory path
     */
    public static Path getBaseDirectory() {
        return baseDirectory;
    }
    
    /**
     * Set the base directory path for WSL2 (Windows Subsystem for Linux).
     * This is used when running Docker in WSL2 mode on Windows.
     * The path is relative to the WSL user's home directory.
     * <p>
     * Example:
     * <pre>{@code
     * DockerProvider.setWslBaseDirectory(".my-docker-data");
     * // Results in ~/.my-docker-data/ inside WSL2
     * }</pre>
     *
     * @param path The WSL base directory path (relative to home)
     * @throws IllegalArgumentException if the path is empty, absolute or contains {@code ..}, or
     *                                  contains a control character or one of {@code " $ `} and backslash
     */
    public static void setWslBaseDirectory(String path) {
        if (path == null || path.trim().isEmpty() || path.startsWith("/") || Arrays.asList(path.split("/")).contains("..")
                || UNSAFE_IN_WSL_COMMAND.matcher(path).find()) {
            throw new IllegalArgumentException("The WSL base directory has to be a path below the home directory, "
                    + "without '..', control characters, double quotes, backslashes, '$' and '`': " + path);
        }
        wslBaseDirectory = path;
    }
    
    /**
     * Get the WSL base directory path.
     *
     * @return The WSL base directory path (relative to home)
     */
    public static String getWslBaseDirectory() {
        return wslBaseDirectory;
    }
    
    /**
     * Reset the base directory to the default ({@code ~/.docker-java/}).
     */
    public static void resetBaseDirectory() {
        baseDirectory = DEFAULT_DOCKER_DIR;
        wslBaseDirectory = DEFAULT_WSL_BASE;
    }
    
    /**
     * @deprecated Use {@link #getBaseDirectory()} instead
     */
    @Deprecated
    protected static final Path DOCKER_DIR = DEFAULT_DOCKER_DIR;

    public static DockerProvider get() {
        String os = System.getProperty("os.name").toLowerCase();
        if (os.contains("win")) {
            return new WindowsDockerProvider();
        } else if (os.contains("nix") || os.contains("nux") || os.contains("aix")) {
            return new LinuxDockerProvider();
        } else if (os.contains("mac")) {
            return new MacDockerProvider();
        } else {
            throw new UnsupportedOperationException("Unsupported operating system: " + os);
        }
    }

    /**
     * Get the unique instance ID for this provider.
     * Each provider instance has a unique ID to allow multiple instances to run simultaneously.
     *
     * @return The unique instance identifier
     */
    public abstract String getInstanceId();

    /**
     * Start the Docker daemon.
     * This will always start a new managed Docker daemon instance.
     * The daemon will use isolated paths to avoid conflicts with Docker Desktop or other instances.
     *
     * @throws IOException if an I/O error occurs during startup
     * @throws InterruptedException if the thread is interrupted during startup
      * @throws IOException if an I/O error occurs during startup
      * @throws InterruptedException if the thread is interrupted during startup
     */
    public abstract void start() throws IOException, InterruptedException;

    /**
     * Get a DockerClient for interacting with the Docker daemon.
     * The client can be used to manage containers, images, volumes, networks, etc.
     *
     * @return the DockerClient instance
      * @return the DockerClient instance
     */
    public abstract DockerClient getClient();

    /**
     * Stop the Docker daemon if it was started by this provider.
     * This will also clean up the instance-specific directories.
     */
    public abstract void stop();

    /**
     * Ensure Docker is installed.
     * Downloads and installs Docker if necessary.
     *
     * @throws IOException if an I/O error occurs during installation
      * @throws IOException if an I/O error occurs during installation
     */
    public abstract void ensureInstalled() throws IOException;

    /**
     * Get the Docker host URL for connecting to this provider's Docker daemon.
     * This can be used as the {@code DOCKER_HOST} environment variable or passed
     * to other tools that need to connect to this Docker instance.
     * <p>
     * Returns values like:
     * <ul>
     *   <li>{@code unix:///path/to/docker.sock} (Linux)</li>
     *   <li>{@code npipe:////./pipe/docker_java_abc123} (Windows native)</li>
     *   <li>{@code tcp://localhost:2375} (macOS Lima, Windows WSL2)</li>
     * </ul>
     * <p>
     * Must be called after {@link #start()}.
     *
     * @return The Docker host URL string
     */
    public abstract String getDockerHost();

    /**
     * Check if NVIDIA GPU is available on this system.
     * @return true if an NVIDIA GPU is detected, false otherwise
     */
    public boolean isNvidiaGpuAvailable() {
        return false;
    }

    /**
     * Check if NVIDIA Container Toolkit is installed.
     * The toolkit is required to pass GPUs to Docker containers.
     * @return true if installed, false otherwise
     */
    public boolean isNvidiaContainerToolkitInstalled() {
        return false;
    }

    /**
     * Ensure NVIDIA Container Toolkit is installed if an NVIDIA GPU is available.
     * This method will automatically install the toolkit if:
     * - An NVIDIA GPU is detected
     * - The toolkit is not already installed
     * 
     * @throws IOException if installation fails
     */
    public void ensureNvidiaContainerToolkit() throws IOException {}

    /**
     * Install NVIDIA Container Toolkit.
     * This enables GPU passthrough to Docker containers.
     * 
     * @throws IOException if installation fails
     */
    public void installNvidiaContainerToolkit() throws IOException {
        throw new UnsupportedOperationException("NVIDIA Container Toolkit installation not supported on this platform");
    }
}
