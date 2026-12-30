package io.github.intisy.docker;

import java.util.ArrayList;
import java.util.List;

/** Answers for the network and the exit of the program, and skips the waiting. */
class TestProvider extends WindowsDockerProvider {
    boolean portTaken;
    boolean daemonAnswers = true;
    int interruptedPause;
    final List<String> triedHosts = new ArrayList<>();
    final List<Thread> exitHooks = new ArrayList<>();
    private int pauses;

    TestProvider(FakeSystem system, SetupConsent consent) {
        super(system, consent);
    }

    @Override
    void pause(long milliseconds) throws InterruptedException {
        if (++pauses == interruptedPause) {
            throw new InterruptedException("interrupted by the test");
        }
    }

    @Override
    boolean isPortOpen(String host, int port) {
        triedHosts.add(host);
        return portTaken;
    }

    @Override
    long daemonTimeoutMillis() {
        return 50;
    }

    @Override
    boolean testDockerConnection(String host, int port) {
        return daemonAnswers && "localhost".equals(host);
    }

    @Override
    void addExitHook(Thread hook) {
        exitHooks.add(hook);
    }

    @Override
    void removeExitHook(Thread hook) {
        exitHooks.remove(hook);
    }
}
