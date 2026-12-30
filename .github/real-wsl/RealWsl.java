import io.github.intisy.docker.DockerClient;
import io.github.intisy.docker.DockerProvider;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class RealWsl {
    public static void main(String[] args) throws Exception {
        String mode = System.getProperty("mode", "stop");
        System.out.println("PROBE console=" + (System.console() != null));
        System.out.println("PROBE pid " + ProcessHandle.current().pid());
        DockerProvider provider = DockerProvider.get();
        if (System.getProperty("instance") != null) {
            drawTheInstance(provider, System.getProperty("instance"));
        }
        if (System.getProperty("subnet") != null) {
            int id = 10000000;
            while (18 + Math.abs(Integer.toString(id).hashCode() % 14) != Integer.getInteger("subnet")) {
                id++;
            }
            drawTheInstance(provider, Integer.toString(id));
        }
        if (mode.startsWith("interrupt")) {
            interruptOnceIn(System.getProperty("interruptIn"), Thread.currentThread());
        }
        if (mode.equals("halt")) {
            haltOnceIn("isOwnDaemonAnswering", Long.getLong("haltAfter"), Thread.currentThread());
        }
        try {
            provider.start();
        } catch (Exception e) {
            System.out.println("PROBE start failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if (mode.equals("interrupt")) {
                Thread.sleep(3000);
                System.out.println("PROBE after interrupt, without stop:");
                listListeners();
                Thread.sleep(1000);
            }
            return;
        }
        System.out.println("PROBE host " + provider.getDockerHost());
        useDocker(provider.getClient());
        if (Boolean.getBoolean("twice")) {
            String host = provider.getDockerHost();
            provider.start();
            provider.getClient().version().exec();
            System.out.println("PROBE second start " + (host.equals(provider.getDockerHost()) ? "did nothing" : "moved to " + provider.getDockerHost()));
        }
        if (mode.equals("stop-busy")) {
            String id = provider.getClient().createContainer("alpine:latest").withCmd("sleep", "3000").exec().getId();
            provider.getClient().startContainer(id).exec();
            System.out.println("PROBE stops with a running container");
        }
        if (mode.equals("stop-on-go")) {
            System.out.println("PROBE ready");
            waitForGo(1);
            provider.stop();
            System.out.println("PROBE stopped");
            return;
        }
        if (mode.equals("restart-on-go")) {
            restartOnGo(provider);
            return;
        }
        if (mode.equals("hold")) {
            System.out.println("PROBE ready");
            Thread.sleep(600000);
        }
        if (mode.equals("exit")) {
            System.out.println("PROBE ends without stop");
            System.exit(0);
        }
        Thread.sleep(60000);
        System.out.println("PROBE version after an idle minute " + provider.getClient().version().exec().getVersion());
        System.out.println("PROBE while running:");
        listListeners();
        provider.stop();
        Thread.sleep(3000);
        System.out.println("PROBE after stop:");
        listListeners();
        System.out.println("PROBE done");
    }

    private static void restartOnGo(DockerProvider provider) throws Exception {
        System.out.println("PROBE ready");
        for (int step = 1; step <= 3; step++) {
            waitForGo(step);
            try {
                provider.start();
                System.out.println("PROBE start " + step + " ready at " + provider.getDockerHost() + " version "
                        + provider.getClient().version().exec().getVersion());
            } catch (Exception e) {
                System.out.println("PROBE start " + step + " failed: " + e.getMessage());
            }
        }
        waitForGo(4);
        provider.stop();
        System.out.println("PROBE stopped");
    }

    private static void waitForGo(int step) throws Exception {
        while (!new File(System.getProperty("go") + step).exists()) {
            Thread.sleep(200);
        }
    }

    private static void useDocker(DockerClient client) throws Exception {
        System.out.println("PROBE version " + client.version().exec().getVersion());
        System.out.println("PROBE existing containers " + client.listContainers().withShowAll(true).exec().stream()
                .map(container -> String.join(",", container.getNames())).collect(Collectors.toList()));
        client.pullImage("alpine").withTag("latest").exec(5, TimeUnit.MINUTES);
        String id = client.createContainer("alpine:latest").withCmd("echo", "hello from a container").exec().getId();
        client.startContainer(id).exec();
        client.waitContainer(id).exec();
        System.out.println("PROBE container said: " + client.logs(id).withStdout(true).exec().trim());
        client.removeContainer(id).exec();
    }

    /** The library draws its id at random; an equal port is forced by overwriting the drawn id with one of equal hash. */
    private static void drawTheInstance(DockerProvider provider, String id) throws Exception {
        Field instanceId = provider.getClass().getDeclaredField("instanceId");
        instanceId.setAccessible(true);
        instanceId.set(provider, id);
        Method preferredPort = provider.getClass().getDeclaredMethod("preferredPort");
        preferredPort.setAccessible(true);
        System.out.println("PROBE wants " + preferredPort.invoke(provider));
    }

    /** Ends the program as a hard kill does, without any exit hook. */
    private static void haltOnceIn(String method, long after, Thread starter) {
        Thread watcher = new Thread(() -> {
            while (Arrays.stream(starter.getStackTrace()).noneMatch(frame -> frame.getMethodName().equals(method))) {
                Thread.onSpinWait();
            }
            try {
                Thread.sleep(after);
            } catch (InterruptedException e) {
                return;
            }
            System.out.println("PROBE halts");
            System.out.flush();
            Runtime.getRuntime().halt(1);
        });
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void interruptOnceIn(String method, Thread starter) {
        Thread watcher = new Thread(() -> {
            while (Arrays.stream(starter.getStackTrace()).noneMatch(frame -> frame.getMethodName().equals(method))) {
                Thread.onSpinWait();
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
            System.out.println("PROBE interrupts in " + method);
            starter.interrupt();
        });
        watcher.setDaemon(true);
        watcher.start();
    }

    private static void listListeners() throws Exception {
        for (String line : run("wsl", "-u", "root", "-e", "bash", "-c", "ss -tlnpH; pgrep -a -x socat; pgrep -a -x dockerd").split("\\R")) {
            System.out.println("  WSL " + line);
        }
        for (String line : run("cmd", "/c", "netstat -an | findstr LISTENING").split("\\R")) {
            System.out.println("  WINDOWS " + line);
        }
    }

    private static String run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        try (InputStream in = process.getInputStream()) {
            return new String(in.readAllBytes());
        }
    }
}
