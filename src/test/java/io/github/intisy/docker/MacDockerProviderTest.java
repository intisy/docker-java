package io.github.intisy.docker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
public class MacDockerProviderTest {

    @Test
    @DisplayName("Docker in the Lima VM listens on loopback only and is forwarded to loopback only")
    void virtualMachineListensOnLoopback() {
        String config = new MacDockerProvider().createLimaConfig();

        assertTrue(config.contains("\"tcp://127.0.0.1:2375\""), config);
        assertTrue(config.contains("  - guestIP: \"127.0.0.1\"\n"), config);
        assertTrue(config.contains("    hostIP: \"127.0.0.1\"\n"), config);
        assertFalse(config.contains("0.0.0.0"), config);
    }

    @Test
    @DisplayName("the configuration written into a running VM listens on loopback only")
    void repairedConfigurationListensOnLoopback() {
        assertTrue(MacDockerProvider.LISTEN_ON_TCP_COMMAND.contains("\"tcp://127.0.0.1:2375\""));
        assertFalse(MacDockerProvider.LISTEN_ON_TCP_COMMAND.contains("0.0.0.0"));
    }
}
