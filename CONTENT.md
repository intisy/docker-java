## Quick start

```groovy
plugins {
    id "java"
    id "io.github.intisy.github-gradle" version "1.11.3"
}

repositories {
    mavenCentral()
}

dependencies {
    githubImplementation "intisy:docker-java:1.3.0:standalone"
}
```

```java
import io.github.intisy.docker.DockerClient;
import io.github.intisy.docker.DockerProvider;

public class Main {
    public static void main(String[] args) throws Exception {
        DockerProvider provider = DockerProvider.get();
        provider.start();
        try (DockerClient client = provider.getClient()) {
            System.out.println(client.version().exec().getVersion());
        } finally {
            provider.stop();
        }
    }
}
```

Take the `standalone` jar: it contains the libraries docker-java needs.

`start()` downloads what is missing and starts a Docker daemon of its own. On Windows it may have to change your system
first, and asks before it does, as described below.

## What it does

A Java library (Java 8 or later) for programs that need Docker on a computer where nobody installed it. It installs and
starts a daemon, and its client handles containers, images, volumes, networks and exec.

```java
client.pullImage("alpine").withTag("latest").exec(5, TimeUnit.MINUTES);
String id = client.createContainer("alpine:latest").withCmd("echo", "hello").exec().getId();
client.startContainer(id).exec();
client.waitContainer(id).exec();
System.out.println(client.logs(id).withStdout(true).exec());
client.removeContainer(id).exec();
```

To talk to a daemon that already runs, use `DockerClient.createDefault()` without a provider.

## What happens on each system

| system | what `start()` does |
|---|---|
| Linux | downloads the Docker binaries to `~/.docker-java` and runs them rootless, also as root; the system must allow rootless Docker |
| Windows as administrator | enables the Windows Containers feature and runs the Windows Docker daemon, which runs Windows containers |
| Windows without administrator | runs Docker inside WSL2 and installs it there with the script from get.docker.com |
| macOS | downloads Lima, creates an Ubuntu virtual machine and installs Docker in it |

In WSL2 and on macOS the daemon listens on TCP without TLS and without a password.

## Consent to system changes

On Windows the library may need to install Ubuntu, Docker or `socat` in WSL2, add a `sudo` rule that lets your WSL user
run `dockerd` without a password, or enable a Windows feature. It does none of this without a yes:

| `docker.auto.setup` | what happens |
|---|---|
| not set | the library asks on the console; without a console, or without an answer, it changes nothing |
| `true` | it makes the changes without asking |
| `false` | it never makes them |

A program without a console, such as a service or a window application, therefore has to start with
`-Ddocker.auto.setup=true`, or call `System.setProperty("docker.auto.setup", "true")` once its user agreed. Where a
change is needed and nobody agreed, the call fails, and the message says what to set or what to run yourself.

Version 1.3.0 and earlier took a missing answer as yes.

### Remove the `sudo` rule of an earlier version

Up to 1.3.0, installing the NVIDIA Container Toolkit wrote a rule that lets your WSL user run every command as root
without a password. The library no longer needs it, and an update does not remove it. Look for it inside WSL:

```bash
sudo grep -r "NOPASSWD: ALL" /etc/sudoers.d
```

If this names the file `/etc/sudoers.d/nopasswd-` followed by your user name, and you did not write it yourself, remove
it:

```bash
sudo rm "/etc/sudoers.d/nopasswd-$USER"
```

The rule for `dockerd` is in `/etc/sudoers.d/dockerd`. The library still needs it to start Docker in WSL2; remove it the
same way when you stop using the library.

## Settings

| setting | default | meaning |
|---|---|---|
| `-Ddocker.auto.setup` | not set | consent to system changes, see above |
| `-Ddocker.auto.update` | `true` | replace the downloaded binaries when a newer Docker exists (Linux, Windows) |
| `-Ddocker.force.rootless` | `true` | `false` runs a normal daemon when the program runs as root on Linux |

## More

- GPU: in WSL2, `ensureNvidiaContainerToolkit()` installs the NVIDIA Container Toolkit, with the same consent.
- `io.github.intisy.docker.registry` can add a layer to an image and push it to a registry without a daemon.
