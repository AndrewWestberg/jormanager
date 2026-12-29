package com.swiftmako.jormanager.controllers.utils

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import io.ktor.utils.io.pool.DefaultPool
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.experimental.and
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SSHRuntimeException
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

class HostConnectionTest {
    private val log by lazy { LoggerFactory.getLogger("HostConnectionTest") }

    @Test
    @Disabled
    fun testMultilineStringToFile() {
        val systemdContent =
            """
                                |[Unit]
                                |Description=Cardano Haskell Node - tickr
                                |After=syslog.target
                                |StartLimitIntervalSec=0
                                |
                                |[Service]
                                |Type=simple
                                |Restart=always
                                |RestartSec=5
                                |User=westbam
                                |LimitNOFILE=131072
                                |WorkingDirectory=/home/westbam/haskell/tickr
                                |EnvironmentFile=/home/westbam/haskell/tickr/env
                                |ExecStart=/home/westbam/.local/bin/cardano-node \\
                                |  +RTS -N8 -RTS run \\
                                |  --topology ${'$'}{TOPOLOGY} \\
                                |  --database-path ${'$'}{DATABASE_PATH} \\
                                |  --socket-path ${'$'}{SOCKET_PATH} \\
                                |  --host-addr ${'$'}{HOST_ADDR} \\
                                |  --port ${'$'}{PORT} \\
                                |  --config ${'$'}{CONFIG}
                                |KillSignal="SIGINT"
                                |RestartKillSignal="SIGINT"
                                |SyslogIdentifier=tickr-node
                                |
                                |[Install]
                                |WantedBy=multi-user.target
            """.trimMargin()

        val hostConnection = HostConnection(Host(0, "local", "", "", "", "", 22, "", ""))
        hostConnection.sudoCommandWriteFile(
            "/home/westbam/haskell/tickr-node.service",
            systemdContent,
            "******************"
        )
    }

    @Test
    @Disabled
    fun testQueryAddress() {
        val host =
            Host(0, "local", "/home/westbam/.local/bin/cardano-cli", "", "", "", 22, "", "/home/westbam/haskell")
        val defaultNode =
            Node(
                id = 0,
                hostId = 0,
                parentId = null,
                color = "",
                type = "relay",
                processorThreads = 8,
                name = "local",
                listen = "127.0.0.1",
                port = 22,
                promPort = 12789,
                tracingHost = null,
                genesisByronFileId = 0,
                genesisShelleyFileId = 0,
                genesisAlonzoFileId = 0,
                genesisConwayFileId = 0,
                configFileId = 0,
                isDefault = true,
            )
        val hostConnection = HostConnection(host, defaultNode)
        val output =
            hostConnection.command(
                "${host.cardanoCliPath} babbage query utxo --address 60f9a5546c4d82ee112781dd02074a8b4a68e33ecced8a27e24bd2642b --testnet-magic 42"
            )
        println(output)
    }

    @Test
    fun testIsPortUsed() {
        val host =
            Host(0, "local", "/home/westbam/.local/bin/cardano-cli", "", "", "", 22, "", "/home/westbam/haskell")
        val defaultNode =
            Node(
                id = 0,
                hostId = 0,
                parentId = null,
                color = "",
                type = "relay",
                processorThreads = 8,
                name = "local",
                listen = "127.0.0.1",
                port = 22,
                promPort = 12789,
                tracingHost = null,
                genesisByronFileId = 0,
                genesisShelleyFileId = 0,
                genesisAlonzoFileId = 0,
                genesisConwayFileId = 0,
                configFileId = 0,
                isDefault = true,
            )
        val hostConnection = HostConnection(host, defaultNode)
        val port = 12955
        val output = hostConnection.command("ss -tulw").trim().contains(":$port")
        println(output)
    }

    @Test
    fun `remoteSudoCommand uses non-interactive sudo -n when password is null or blank and passes POSIX syntax check`() {
        val remoteHost =
            Host(
                id = 1L,
                type = "remote",
                cardanoCliPath = "/usr/local/bin/cardano-cli",
                cardanoNodePath = "/usr/local/bin/cardano-node",
                hostname = "relay.pool.io",
                sshUser = "ubuntu",
                sshPort = 22,
                sshPemPath = "/tmp/id_ed25519",
                nodeHomePath = "/opt/cardano",
            )
        val executedCommands = mutableListOf<String>()
        val stdinPayloads = mutableListOf<String>()

        val pool =
            singleClientPool { execCommand ->
                executedCommands += execCommand
                val stdin = ByteArrayOutputStream()
                mockSessionCommand(
                    stdout = "/opt/cardano\n",
                    stderr = "",
                    exitCode = 0,
                    stdinSink = stdin,
                    onJoin = { stdinPayloads += stdin.toString(StandardCharsets.UTF_8) },
                )
            }

        val conn = HostConnection(remoteHost, clientPool = pool)
        assertThat(conn.sudoCommand("pwd", null).trim()).isEqualTo("/opt/cardano")
        assertThat(conn.sudoCommand(listOf("systemctl", "restart", "core-node.service"), "   ")).isEqualTo("/opt/cardano\n")

        assertThat(executedCommands)
            .containsExactly(
                "sudo -n -- pwd",
                "sudo -n -- systemctl restart core-node.service",
            ).inOrder()
        assertThat(stdinPayloads).containsExactly("", "")

        for (cmd in executedCommands) {
            val syntaxExit = ProcessBuilder("/bin/sh", "-n", "-c", cmd).start().waitFor()
            assertThat(syntaxExit).isEqualTo(0)
        }
    }

    @Test
    fun `remoteSudoCommand pipes quoted passwords over stdin without command interpolation or error leakage`() {
        val remoteHost =
            Host(
                id = 2L,
                type = "remote",
                cardanoCliPath = "/usr/local/bin/cardano-cli",
                cardanoNodePath = "/usr/local/bin/cardano-node",
                hostname = "core.pool.io",
                sshUser = "ubuntu",
                sshPort = 22,
                sshPemPath = "/tmp/id_ed25519",
                nodeHomePath = "/opt/cardano",
            )
        val trickyPassword = "O'Reilly\$ecret`pw\"!"
        var capturedCommand = ""
        val capturedStdin = ByteArrayOutputStream()

        val okPool =
            singleClientPool { execCommand ->
                capturedCommand = execCommand
                mockSessionCommand(
                    stdout = "done\n",
                    stderr = "",
                    exitCode = 0,
                    stdinSink = capturedStdin,
                )
            }

        val conn = HostConnection(remoteHost, clientPool = okPool)
        val out = conn.sudoCommand(listOf("install", "-m", "644", "/tmp/a b'c.tmp", "/etc/systemd/system/node.service"), trickyPassword)
        assertThat(out).isEqualTo("done\n")
        assertThat(capturedCommand).isEqualTo("sudo -S -k -p '' -- install -m 644 '/tmp/a b'\\''c.tmp' /etc/systemd/system/node.service")
        assertThat(capturedCommand).doesNotContain(trickyPassword)
        assertThat(capturedStdin.toString(StandardCharsets.UTF_8)).isEqualTo("$trickyPassword\n")
        assertThat(ProcessBuilder("/bin/sh", "-n", "-c", capturedCommand).start().waitFor()).isEqualTo(0)

        // Verify failure redacts secret even if remote stderr echoes it
        val failingPool =
            singleClientPool {
                mockSessionCommand(
                    stdout = "",
                    stderr = "Sorry, try again ($trickyPassword)",
                    exitCode = 1,
                    stdinSink = ByteArrayOutputStream(),
                )
            }
        val failingConn = HostConnection(remoteHost, clientPool = failingPool)
        val thrown =
            assertThrows(SSHRuntimeException::class.java) {
                failingConn.sudoCommand("systemctl daemon-reload", trickyPassword)
            }
        assertThat(thrown.message).doesNotContain(trickyPassword)
        assertThat(thrown.message).contains("[REDACTED]")
    }

    @Test
    fun `localSudoCommand and sudoCommandWriteFile use unique temp files, pipe stdin safely, and clean up on failure`() {
        val workDir = Files.createTempDirectory("jm-sudo-test-")
        try {
            val argsLog = workDir.resolve("sudo-args.log")
            val stdinLog = workDir.resolve("sudo-stdin.log")
            val fakeSudo = workDir.resolve("fake-sudo.sh")
            Files.writeString(
                fakeSudo,
                """
                #!/bin/sh
                printf '%s\n' "$*" >> "${argsLog.toAbsolutePath()}"
                if [ "${'$'}1" = "-S" ]; then
                  IFS= read -r pw || true
                  printf '%s\n' "${'$'}pw" >> "${stdinLog.toAbsolutePath()}"
                  shift 4
                elif [ "${'$'}1" = "-n" ]; then
                  shift 1
                fi
                if [ "${'$'}1" = "--" ]; then shift 1; fi
                if [ "${'$'}1" = "chown" ]; then
                  exit 0
                fi
                exec "${'$'}@"
                """.trimIndent() + "\n",
            )
            Files.setPosixFilePermissions(fakeSudo, PosixFilePermissions.fromString("rwx------"))

            val localHost =
                Host(
                    id = 3L,
                    type = "local",
                    cardanoCliPath = "/bin/true",
                    cardanoNodePath = "/bin/true",
                    hostname = "localhost",
                    sshUser = "jules",
                    nodeHomePath = workDir.toString(),
                )
            val conn = HostConnection(localHost, localSudoBinary = fakeSudo.toAbsolutePath().toString())

            val targetA = workDir.resolve("a.service")
            val targetB = workDir.resolve("b.service")
            val secretPw = "s3cr'et!"

            conn.sudoCommandWriteFile(targetA.toString(), "[Unit]\nDescription=A\n", null)
            conn.sudoCommandWriteFile(targetB.toString(), "[Unit]\nDescription=B\n", secretPw)

            assertThat(Files.readString(targetA)).isEqualTo("[Unit]\nDescription=A\n")
            assertThat(Files.readString(targetB)).isEqualTo("[Unit]\nDescription=B\n")

            val loggedCalls = Files.readAllLines(argsLog)
            val chownCalls = loggedCalls.filter { it.contains("chown root:root /tmp/jormanager-") }
            assertThat(chownCalls).hasSize(2)
            assertThat(chownCalls[0]).startsWith("-n -- chown root:root /tmp/jormanager-")
            assertThat(chownCalls[1]).startsWith("-S -k -p  -- chown root:root /tmp/jormanager-")

            val tempFileA = chownCalls[0].substringAfter("root:root ").trim()
            val tempFileB = chownCalls[1].substringAfter("root:root ").trim()
            assertThat(tempFileA).isNotEqualTo("/tmp/jormanager.tmp")
            assertThat(tempFileA).isNotEqualTo(tempFileB)
            assertThat(
                Files.exists(
                    java.nio.file.Path
                        .of(tempFileA)
                )
            ).isFalse()
            assertThat(
                Files.exists(
                    java.nio.file.Path
                        .of(tempFileB)
                )
            ).isFalse()
            assertThat(Files.readAllLines(stdinLog)).containsExactly(secretPw, secretPw)

            // Verify temp file cleanup when sudo fails before mv completes
            val failingSudo = workDir.resolve("fail-sudo.sh")
            val failArgsLog = workDir.resolve("fail-args.log")
            Files.writeString(
                failingSudo,
                """
                #!/bin/sh
                printf '%s\n' "$*" >> "${failArgsLog.toAbsolutePath()}"
                echo "sudo denied ($secretPw)" >&2
                exit 1
                """.trimIndent() + "\n",
            )
            Files.setPosixFilePermissions(failingSudo, PosixFilePermissions.fromString("rwx------"))
            val failConn = HostConnection(localHost, localSudoBinary = failingSudo.toAbsolutePath().toString())
            val err =
                assertThrows(RuntimeException::class.java) {
                    failConn.sudoCommandWriteFile(workDir.resolve("never.service").toString(), "data", secretPw)
                }
            assertThat(err.message).doesNotContain(secretPw)
            val failedTemp =
                Files
                    .readAllLines(failArgsLog)
                    .first()
                    .substringAfter("root:root ")
                    .trim()
            assertThat(
                Files.exists(
                    java.nio.file.Path
                        .of(failedTemp)
                )
            ).isFalse()
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    private fun singleClientPool(onExec: (String) -> Session.Command): DefaultPool<SSHClient> =
        object : DefaultPool<SSHClient>(2) {
            override fun produceInstance(): SSHClient {
                val client = mockk<SSHClient>(relaxed = true)
                every { client.startSession() } answers {
                    val session = mockk<Session>(relaxed = true)
                    every { session.exec(any()) } answers { onExec(firstArg()) }
                    session
                }
                return client
            }
        }

    private fun mockSessionCommand(
        stdout: String,
        stderr: String,
        exitCode: Int,
        stdinSink: ByteArrayOutputStream,
        onJoin: () -> Unit = {},
    ): Session.Command {
        val cmd = mockk<Session.Command>(relaxed = true)
        every { cmd.outputStream } returns stdinSink
        every { cmd.inputStream } returns ByteArrayInputStream(stdout.toByteArray(StandardCharsets.UTF_8))
        every { cmd.errorStream } returns ByteArrayInputStream(stderr.toByteArray(StandardCharsets.UTF_8))
        every { cmd.join(any(), any()) } answers { onJoin() }
        every { cmd.exitStatus } returns exitCode
        every { cmd.exitErrorMessage } returns ""
        return cmd
    }

    private fun longToBytes(l: Long): ByteArray {
        var lng = l
        val result = ByteArray(Long.SIZE_BYTES)
        for (i in Long.SIZE_BYTES - 1 downTo 0) {
            result[i] = (lng and 0xFF).toByte()
            lng = lng shr java.lang.Byte.SIZE
        }
        return result
    }

    @Test
    fun localCommandAndBashCommandEnforceTimeoutWhileDrainingPipes() {
        val localHost = Host(0, "local", "", "", "localhost", "westbam", 22, "", "/tmp")
        val connection = HostConnection(localHost, localCommandTimeoutSecs = 1L)

        val commandStart = System.nanoTime()
        val commandFailure =
            assertThrows(RuntimeException::class.java) {
                connection.command(listOf("sleep", "10"))
            }
        val commandElapsedMs = (System.nanoTime() - commandStart) / 1_000_000L
        assertThat(commandFailure.cause?.message).contains("timed out after 1s")
        assertThat(commandElapsedMs).isLessThan(5_000L)

        val bashStart = System.nanoTime()
        val bashFailure =
            assertThrows(RuntimeException::class.java) {
                connection.bashCommand("sleep 10", timeoutSecs = 1L)
            }
        val bashElapsedMs = (System.nanoTime() - bashStart) / 1_000_000L
        assertThat(bashFailure.cause?.message).contains("timed out after 1s")
        assertThat(bashElapsedMs).isLessThan(5_000L)
    }

    private fun bytesToLong(b: ByteArray): Long {
        var result: Long = 0
        for (i in 0 until Long.SIZE_BYTES) {
            result = result shl Byte.SIZE_BYTES
            result = result or (b[i] and 0xFF.toByte()).toLong()
        }
        return result
    }
}
