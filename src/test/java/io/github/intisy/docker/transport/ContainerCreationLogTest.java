package io.github.intisy.docker.transport;

import com.sun.net.httpserver.HttpServer;
import io.github.intisy.docker.DockerClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
public class ContainerCreationLogTest {

    @Test
    @DisplayName("creating a container logs no environment value")
    void environmentIsNotLogged() throws Exception {
        HttpServer daemon = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        daemon.createContext("/", exchange -> {
            byte[] body = "{\"Id\":\"abc\",\"Warnings\":[]}".getBytes();
            exchange.sendResponseHeaders(201, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        daemon.start();
        PrintStream original = System.err;
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        System.setErr(new PrintStream(log, true));
        try (DockerClient client = DockerClient.builder()
                .withHost("tcp://localhost:" + daemon.getAddress().getPort()).build()) {
            assertEquals("abc", client.createContainer("alpine").withEnv(java.util.Collections.singletonList("PASSWORD=hunter2")).exec().getId());
        } finally {
            System.setErr(original);
            daemon.stop(0);
        }
        assertTrue(log.toString().contains("Creating container"), log.toString());
        assertFalse(log.toString().contains("hunter2"), log.toString());
    }
}
