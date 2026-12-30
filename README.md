# Docker Java

Archives containing JAR files are available as [releases](https://github.com/intisy/docker-java/releases).

## What is docker-java?

Docker-java provides a standalone Docker server for Java.

## Usage in private projects

 * Maven (inside the `pom.xml` file)
```xml
  <repository>
      <id>github</id>
      <url>https://maven.pkg.github.com/intisy/docker-java</url>
      <snapshots><enabled>true</enabled></snapshots>
  </repository>
  <dependency>
      <groupId>io.github.intisy</groupId>
      <artifactId>docker-java</artifactId>
      <version>1.4.0</version>
  </dependency>
```

 * Maven (inside the `settings.xml` file)
```xml
  <servers>
      <server>
          <id>github</id>
          <username>your-username</username>
          <password>your-access-token</password>
      </server>
  </servers>
```

 * Gradle (inside the `build.gradle.kts` or `build.gradle` file)
```groovy
  repositories {
      maven {
          url "https://maven.pkg.github.com/intisy/docker-java"
          credentials {
              username = "<your-username>"
              password = "<your-access-token>"
          }
      }
  }
  dependencies {
      implementation 'io.github.intisy:docker-java:1.4.0'
  }
```

## Usage in public projects

 * Gradle (inside the `build.gradle.kts` or `build.gradle` file)
```groovy
  plugins {
      id "io.github.intisy.github-gradle" version "1.3.7"
  }
  dependencies {
      githubImplementation "intisy:docker-java:1.4.0"
  }
```

Once you have it installed you can use it like so:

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

In WSL2 and on macOS the daemon listens on a TCP port of 127.0.0.1, without TLS and without a password. Every program and
user on the same computer can control it, which amounts to root in WSL or in the virtual machine. It does not
listen on the network, and since version 1.4.0 the daemon in WSL2 is reachable from Windows as `localhost` only, no
longer through the address of WSL.

WSL2 passes the port on to Windows through `localhostForwarding`, which is on by default. If you switched it off in
`%UserProfile%\.wslconfig`, set `localhostForwarding=true` below `[wsl2]` and run `wsl --shutdown`.

Since version 1.4.0, both the library's own daemon in WSL2 and the port to the Docker already installed there end with
your program. Up to 1.3.0 the daemon kept running after a program that did not call `stop()`:

- `stop()` ends them, and so does a normal end of the program that forgot to call it. The directory of the library's own
  daemon below `~/.docker-java/instances` in WSL is removed too, with its images, containers and volumes. It stays, with
  a warning, while something is mounted in it: a volume that binds a folder of yours stays mounted when the daemon ended
  before its containers. Where WSL runs a containerd of its own (`/run/containerd/containerd.sock`), as the Docker package
  sets it up, the images are not in that directory but in `/var/lib/containerd`, shared with the Docker installed there,
  and stay there.
- If the program crashes or is killed, its connection into WSL closes, and WSL ends them within seconds. That directory
  then stays.
- If only the daemon dies, `start()` starts it again with the same images, containers and volumes.
- The Docker service that was already installed in WSL keeps running in every case.

**Before you delete such a directory yourself, run `wsl --shutdown`.** It ends every mount; deleting the directory while a
folder of yours is mounted in it deletes your files. It also stops every other WSL distribution, Docker Desktop included,
so save your work there first. Most of the directory belongs to root, so then run
`sudo rm -rf ~/.docker-java/instances/<id>` inside WSL.

The library's own daemon takes a free port from 2376 to 3374, another one when a different program was faster, so ask
`getDockerHost()` for it after `start()`. A second `start()` while Docker runs does nothing.

All WSL distributions share one network, so when a second program starts such a daemon, or a Docker runs in another
distribution, the containers that were there first can lose published ports and their way to the outside, also after the
second daemon ended. For an installed Docker `systemctl restart docker` and a restart of its containers bring that back;
for another program its own `stop()` and `start()`.

## Consent to system changes

**If you used version 1.3.0 or earlier:** it took a missing answer as yes, so it may have written `sudo` rules without
asking, and an update does not remove them. See them inside WSL with:

```bash
sudo grep -r NOPASSWD /etc/sudoers.d
```

Remove those you do not want:

```bash
sudo rm "/etc/sudoers.d/nopasswd-$USER"
sudo rm /etc/sudoers.d/dockerd
```

- `nopasswd-` followed by your user name lets your user run every command as root. It came with the NVIDIA Container
  Toolkit, and the library no longer needs it.
- `dockerd` lets your user run `dockerd` as root. A rule you added by hand after an error message is in
  `docker-java-dockerd`.

With any of these rules `start()` runs `dockerd` as root without asking, also with `docker.auto.setup=false`. Only when
all of them are gone does the library ask again.

On Windows the library may need to do one of these, and does none of them without a yes (the two exceptions are below):

- install Ubuntu in WSL2, or enable a Windows feature, as administrator
- install Docker in WSL2 as root
- use the Docker already installed in WSL2: as root, start its service if it is not running, install `socat` and open port 2375 on 127.0.0.1
- add a `sudo` rule that lets your WSL user run `dockerd` without a password, which amounts to root for that user
- install the NVIDIA Container Toolkit in WSL2 as root

| `docker.allow.system.changes` | what happens |
|---|---|
| not set | the library asks on the console; without a console, or without an answer, it changes nothing |
| `true` | it does all of the above without asking |
| anything else | it does none of it |

A program without a console, such as a service or a window application, therefore has to start with
`-Ddocker.allow.system.changes=true`, or call `System.setProperty("docker.allow.system.changes", "true")` once its user
agreed. That holds for an elevated service too: up to 1.3.0 it enabled the Windows Containers feature without asking, and
now `start()` fails without consent while that feature is off. Where a change is needed and nobody agreed, the call
fails, and the message says what to set or what to run yourself.

`-Ddocker.auto.setup=false` still means never, whatever else is set, and silences the question that otherwise comes on
every `start()` when Docker is already installed in WSL2. `-Ddocker.auto.setup=true` is not a consent: it is
the same as leaving it out.

Two things run as root in WSL2 without a question, whatever is set: `start()` runs `dockerd` through a `sudo` rule that
already exists, and `stop()` ends the `dockerd` that the library itself started. A small process as root waits beside
that `dockerd` to end it when your program is gone.

If nobody agrees to use the Docker already installed in WSL2, the library starts a separate daemon, in which that
Docker's images and containers are not visible, and logs a warning. It does so only while that Docker is stopped. While it
runs, `start()` fails and says what to set, because a second daemon would cut that Docker's containers off the network. It
also fails when you agreed but that Docker cannot be used: when `socat` is missing and `apt-get` cannot install it, or
when another program has port 2375. A Docker in WSL2 that listens on port 2375 itself (`hosts` in its `daemon.json`) is
used as it is, without a question, and `stop()` leaves it alone.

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

## License

[![Apache License 2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
