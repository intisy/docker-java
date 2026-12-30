package io.github.intisy.docker;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.util.HashMap;
import java.util.Map;

/**
 * Runs each test with both consent settings unset and puts the originals back.
 */
final class SetupSettings implements BeforeEachCallback, AfterEachCallback {

    private static final String[] NAMES = {"docker.auto.setup", "docker.allow.system.changes"};

    private final Map<String, String> originals = new HashMap<>();

    @Override
    public void beforeEach(ExtensionContext context) {
        for (String name : NAMES) {
            originals.put(name, System.getProperty(name));
            System.clearProperty(name);
        }
    }

    @Override
    public void afterEach(ExtensionContext context) {
        originals.forEach((name, value) -> {
            if (value == null) {
                System.clearProperty(name);
            } else {
                System.setProperty(name, value);
            }
        });
    }
}
