package io.github.intisy.docker;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Answers for the network and the exit of the program, and skips the waiting. */
class TestProvider extends WindowsDockerProvider {
    boolean portTaken;
    boolean daemonAnswers = true;
    boolean ownDaemonAnswers;
    String foreignInfo = "";
    String infoOnForwardedPort = "";
    int preferredPort = 2500;
    final Set<Integer> takenPorts = new HashSet<>();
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
    int preferredPort() {
        return preferredPort;
    }

    @Override
    boolean isFreeOnWindows(int port) {
        return !takenPorts.contains(port);
    }

    @Override
    String readInfo(int port) {
        if (port == 2375) {
            return infoOnForwardedPort;
        }
        if (takenPorts.contains(port)) {
            return foreignInfo;
        }
        return ownDaemonAnswers ? "{\"DockerRootDir\":\"/home/alice/.docker-java/instances/" + getInstanceId() + "/data\"}" : "";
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
