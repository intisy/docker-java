import io.github.intisy.docker.DockerClient;
import io.github.intisy.docker.DockerProvider;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

public class RealWsl {
    public static void main(String[] args) throws Exception {
        System.out.println("PROBE console=" + (System.console() != null));
        DockerProvider provider = DockerProvider.get();
        try {
            provider.start();
        } catch (Exception e) {
            System.out.println("PROBE start failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return;
        }
        try {
            System.out.println("PROBE host " + provider.getDockerHost());
            DockerClient client = provider.getClient();
            System.out.println("PROBE version " + client.version().exec().getVersion());
            System.out.println("PROBE existing containers " + client.listContainers().withShowAll(true).exec().stream()
                    .map(container -> String.join(",", container.getNames())).collect(java.util.stream.Collectors.toList()));
            client.pullImage("alpine").withTag("latest").exec(5, TimeUnit.MINUTES);
            String id = client.createContainer("alpine:latest").withCmd("echo", "hello from a container").exec().getId();
            client.startContainer(id).exec();
            client.waitContainer(id).exec();
            System.out.println("PROBE container said: " + client.logs(id).withStdout(true).exec().trim());
            client.removeContainer(id).exec();
            Thread.sleep(60000);
            System.out.println("PROBE version after an idle minute " + client.version().exec().getVersion());
        } catch (Exception e) {
            System.out.println("PROBE client failed: " + e);
            e.printStackTrace(System.out);
        } finally {
            System.out.println("PROBE listeners while running:\n" + inWsl("ss -tlnpH; pgrep -a socat; pgrep -a dockerd"));
            System.out.println("PROBE Windows listeners:\n" + run("cmd", "/c", "netstat -an -p tcp | findstr LISTENING & netstat -an -p tcpv6 | findstr LISTENING"));
            provider.stop();
            Thread.sleep(3000);
            System.out.println("PROBE listeners after stop:\n" + inWsl("ss -tlnpH; pgrep -a socat; pgrep -a dockerd"));
        }
    }

    private static String inWsl(String command) throws Exception {
        return run("wsl", "-u", "root", "-e", "bash", "-c", command);
    }

    private static String run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        try (InputStream in = process.getInputStream()) {
            for (int n; (n = in.read(buffer)) > 0; ) {
                output.write(buffer, 0, n);
            }
        }
        return output.toString();
    }
}
