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
    githubImplementation "intisy:docker-java:1.4.0:standalone"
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

In WSL2 and on macOS the daemon listens on TCP without TLS and without a password. Whoever reaches the port controls
Docker, which amounts to root in WSL or in the virtual machine.

## Consent to system changes

On Windows the library may need to do one of these, and does none of them without a yes:

- install Ubuntu in WSL2, or enable a Windows feature, as administrator
- install Docker in WSL2 as root
- use the Docker already installed in WSL2: as root, start its service, install `socat` and open port 2375 on 127.0.0.1
- add a `sudo` rule that lets your WSL user run `dockerd` without a password, which amounts to root for that user
- install the NVIDIA Container Toolkit in WSL2 as root

| `docker.allow.system.changes` | what happens |
|---|---|
| not set | the library asks on the console; without a console, or without an answer, it changes nothing |
| `true` | it does all of the above without asking |
| anything else | it does none of it |

A program without a console, such as a service or a window application, therefore has to start with
`-Ddocker.allow.system.changes=true`, or call `System.setProperty("docker.allow.system.changes", "true")` once its user
agreed. Where a change is needed and nobody agreed, the call fails, and the message says what to set or what to run
yourself.

`-Ddocker.auto.setup=false` still means never, whatever else is set. `-Ddocker.auto.setup=true` is not a consent: it is
the same as leaving it out.

Once the `dockerd` rule exists, `start()` uses it without asking again.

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
| `-Ddocker.allow.system.changes` | not set | `true` is consent to system changes, see above |
| `-Ddocker.auto.setup` | not set | `false` forbids system changes, see above |
| `-Ddocker.auto.update` | `true` | replace the downloaded binaries when a newer Docker exists (Linux, Windows) |
| `-Ddocker.force.rootless` | `true` | `false` runs a normal daemon when the program runs as root on Linux |

## More

- GPU: in WSL2, `ensureNvidiaContainerToolkit()` installs the NVIDIA Container Toolkit, with the same consent.
- `io.github.intisy.docker.registry` can add a layer to an image and push it to a registry without a daemon.
