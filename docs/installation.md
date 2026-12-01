# Installation

JorManager is designed to be installed on Linux systems. Most of the commands in this guide will be designed for the Ubuntu distribution, but it should be able to run on others with slight modifications.

For the Dijkstra-aware build, read the [upgrade and operator workflow](dijkstra-upgrade-guide.md) before enabling transactions or provisioning. Musashi Dōjō is the Dijkstra integration baseline; supported Conway installations retain their existing network configuration. The node's observed current era—not an installed version label—selects era-dependent behavior.

For Musashi node/CLI builds, follow the selected [upstream Musashi deployment guidance](https://leios.cardano-scaling.org/docs/testnet/getting-started/) and its dependency requirements. The historical native-library examples below are not a separately qualified Musashi build recipe. Keep exact executable/dependency hashes as qualification evidence rather than imposing independent local Cardano version pins.

## Prepare environment

Update any packages on your system and configure some build environment tools.
```
#!bash

$ sudo apt-get update
...
...

$ sudo apt-get upgrade
...
...
$ sudo apt-get install python3 build-essential pkg-config libffi-dev libgmp-dev libssl-dev libtinfo-dev systemd libsystemd-dev zlib1g-dev make g++ tmux git jq libncursesw5 gnupg aptitude libtool autoconf secure-delete iproute2 bc tcptraceroute dialog libsqlite3-dev
```

## Requirements

### Java 21

JorManager requires Java 21 or higher.

```
#!bash

$ sudo apt-get install openjdk-21-jdk
...
...

$ java -version
openjdk 21.0.8 2025-07-15
OpenJDK Runtime Environment (build 21.0.8+9-Ubuntu-0ubuntu124.04.1)
OpenJDK 64-Bit Server VM (build 21.0.8+9-Ubuntu-0ubuntu124.04.1, mixed mode, sharing)
```
If you get an error stating java is not installed, make sure to perform the steps prior as they contain prerequisites.

If your `java -version` command doesn't show you java 21 as the default, you need run the following command and choose the correct java 21 version.

```
#!bash

$ sudo update-alternatives --config java
[sudo] password for westbam: 
There are 4 choices for the alternative java (providing /usr/bin/java).

  Selection    Path                                            Priority   Status
------------------------------------------------------------
* 0            /usr/lib/jvm/java-21-openjdk-amd64/bin/java      2111      auto mode
  1            /usr/lib/jvm/java-11-openjdk-amd64/bin/java      1111      manual mode
  2            /usr/lib/jvm/java-17-openjdk-amd64/bin/java      1711      manual mode
  3            /usr/lib/jvm/java-21-openjdk-amd64/bin/java      2111      manual mode
  4            /usr/lib/jvm/java-8-openjdk-amd64/jre/bin/java   1081      manual mode

Press <enter> to keep the current choice[*], or type selection number: 

```

### IOG libsodium

Leader logs and the default backend tests require the IOG build of libsodium at `/usr/local/lib/libsodium.so`. The stock distribution package does not provide the Cardano VRF symbols. CI builds the same pinned revision shown below.

```
#!bash

$ git clone https://github.com/input-output-hk/libsodium
...
...

$ cd libsodium
$ git checkout dbb48cce
HEAD is now at dbb48cce
$ DO_NOT_UPDATE_CONFIG_SCRIPTS=1 ./autogen.sh
...
...

$ ./configure
...
...

$ make && make check
...
...

$ sudo make install
...
Libraries have been installed in:
   /usr/local/lib
...

```

### secp256k1

From your source directory (outside the libsodium checkout), build and install secp256k1:

```bash
git clone https://github.com/bitcoin-core/secp256k1.git
cd secp256k1/
git reset --hard ac83be33d0956faf6b7f61a60ab524ef7d6a473a
./autogen.sh
./configure --prefix=/usr --enable-module-schnorrsig --enable-experimental --enable-dev-mode
make
make check
sudo make install
```

### blst

Return to your source directory (outside the secp256k1 checkout), then build and install blst:

```bash
git clone https://github.com/supranational/blst
cd blst
git checkout v0.3.14
./build.sh
cat > libblst.pc << EOF
prefix=/usr/local
exec_prefix=\${prefix}
libdir=\${exec_prefix}/lib
includedir=\${prefix}/include

Name: libblst
Description: Multilingual BLS12-381 signature library
URL: https://github.com/supranational/blst
Version: 0.3.14
Cflags: -I\${includedir}
Libs: -L\${libdir} -lblst
EOF
sudo cp libblst.pc /usr/local/lib/pkgconfig/
sudo cp bindings/blst_aux.h bindings/blst.h bindings/blst.hpp /usr/local/include/
sudo cp libblst.a /usr/local/lib
sudo chmod u=rw,go=r /usr/local/{lib/{libblst.a,pkgconfig/libblst.pc},include/{blst.{h,hpp},blst_aux.h}}
```

### blockio-uring

Install liburing development headers for blockio-uring:

```bash
sudo apt update
sudo apt install -y liburing-dev
```

### libsystemd

Install libsystemd development headers:

```bash
sudo apt update
sudo apt install -y libsystemd-dev
```

### zlib

Install zlib development headers:

```bash
sudo apt update && sudo apt install -y zlib1g-dev
```

### Snappy

Install Snappy development headers:

```bash
sudo apt install -y libsnappy-dev
```

### Protocol Buffers

Install the Protocol Buffers compiler and development headers:

```bash
sudo apt install -y protobuf-compiler libprotobuf-dev
```

## Install cardano-node and cardano-cli locally

In a normal JorManager setup, it's a good practice to have a local passive node on the same machine as JorManager. This node will be used for submitting transactions during the stakepool setup and keeping JorManager in sync with the blockchain. You can choose to have the default node be remote too, but local is the recommended setup for the default node.

You can follow any guide for installing these. I'm linking the one from IOG for reference.

[cardano-node installation](https://docs.cardano.org/getting-started/installing-the-cardano-node)

For Musashi, use the upstream guide and select individual network files from the ordinary catalog or imports. The first relay needs no observer; producer authorization needs a matching connected observer and node-derived era. See the [operator guide](dijkstra-upgrade-guide.md). Conway does not require Dijkstra genesis or BLS.


## Install cardano-node and cardano-cli on remotes

Follow the guide above for installing on any remote server nodes.

Configure remote SSH into the servers using passwordless SSH keys. While it's better security-wise to add a password to your keys, in an automated system like JorManager, this is too much friction to have JorManager prompt you for passwords each and every time it needs to talk to your remote nodes. Make sure you use best practices for securing the JorManager machine itself and any SSH Keys. ed25519 keys are recommended.

[https://medium.com/risan/upgrade-your-ssh-key-to-ed25519-c6e8d60d3c54](https://medium.com/risan/upgrade-your-ssh-key-to-ed25519-c6e8d60d3c54)

> **SSH Host Key Pinning (TOFU):** JorManager pins each remote host's SSH server key SHA-256 fingerprint on first successful connection (Trust On First Use). Newly added or upgraded hosts show `Pending TOFU` until their first connection succeeds. If a remote host's SSH key later changes (for example after a server rebuild), JorManager blocks SSH commands and displays a security warning banner on the **Hosts** page where you can inspect both fingerprints and accept or reset the pinned key using your spending password.

> **Host Preflight Telemetry & Sudo Readiness:** JorManager polls configured local and remote hosts every 60 seconds (skipping any remote host with an unresolved SSH key mismatch) and records OS release, `systemd` init status, non-interactive `sudo -n` readiness, `cardano-node` / `cardano-cli` versions, node home directory presence, and connection latency on the **Hosts** diagnostics panel. Privileged operations (`systemd` / `rsyslog` provisioning and Leios key installation) use `sudo -n --` automatically when passwordless sudo is configured, or pipe an operator-supplied sudo password over standard input without shell interpolation. Unused hosts can be deleted from **Hosts** after spending-password confirmation once all referencing nodes and active Leios installation previews are removed.


## Install JorManager

Now that we have our local JorManager host system configured and any remote nodes, we can setup JorManager itself.

### Install postgresql

```
$ sudo apt-get install postgresql postgresql-contrib pgadmin4-desktop
```

```
$ sudo -u postgres psql
postgres=# create database jormanager;
postgres=# create user jormanager with encrypted password 'jormanager';
postgres=# grant all privileges on database jormanager to jormanager;
postgres=# \q
```

If you use a different database name or password, make note of it and later put it into `application.properties` like:

```
# ---- Database Information ----
spring.datasource.url=jdbc:postgresql://localhost:5432/jormanager_myname
spring.datasource.username=my_username
spring.datasource.password=myPa$$w0rD
```


Next, download the desired JorManager release JAR and `.sha256` checksum file from [GitHub Releases](https://github.com/AndrewWestberg/jormanager/releases) into a directory you control (for example, `~/haskell/jormanager` or `~/haskell/jormanager_test` for a testnet setup), then verify both the SHA-256 checksum and GitHub OIDC build provenance before running the installer.

[JorManager GitHub Releases](https://github.com/AndrewWestberg/jormanager/releases)

```bash
cd ~/haskell/jormanager
VERSION="11.4.0" # Replace with the release version you are installing
wget "https://github.com/AndrewWestberg/jormanager/releases/download/v${VERSION}/jormanager-${VERSION}.jar"
wget "https://github.com/AndrewWestberg/jormanager/releases/download/v${VERSION}/jormanager-${VERSION}.jar.sha256"
sha256sum -c "jormanager-${VERSION}.jar.sha256"
# Expected: jormanager-11.4.0.jar: OK
gh attestation verify "jormanager-${VERSION}.jar" --repo AndrewWestberg/jormanager
rm "jormanager-${VERSION}.jar.sha256"
mv "jormanager-${VERSION}.jar" jormanager.jar
java -jar jormanager.jar install
```

> **Note**: `gh attestation verify` requires the [GitHub CLI](https://cli.github.com/) (`gh auth login`) and verifies OIDC build provenance recorded by `.github/workflows/release.yml` for tags published after automated OIDC release publishing was enabled. Earlier historical tags do not carry OIDC provenance attestations.
![JorManager Installer](images/install.png)

**SAVE YOUR SPENDING PASSWORD** in a secure location!!! If you lose this password, you lose any secret keys stored in JorManager. You're done, kaput, mount your picture on the stakepool operator wall of shame.

## Running

The installer has created several ways for you to run JorManager. If systemd was found on your system, the installer has created systemd scripts for you.
```
$ sudo systemctl start jm.service
$ sudo systemctl stop jm.service
```

If you don't have or use systemd, manual startup/shutdown scripts have been created for you.
```
$ ./startJormanager.sh
$ ./stopJormanager.sh
```

To access JorManager, open a browser to
```
http://localhost:<install_port>
```
![JorManager Dashboard](images/dashboard.png)

If something gets screwed up, you might be instructed to dig into the database. It can be accessed using the PGAdmin app

Continue on to >> [Default Node Setup](defaultnode.md)