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

//    @Test
//    fun testSpamGuildStakeAddresses() {
//        val libraryPath = "/usr/local/lib/libsodium.so"
//        SodiumLibrary.setLibraryPath(libraryPath)
//
//        val isRegistration = false
//
//        val walletUtils =
//            WalletUtils(mockk(), mockk(), mockk(), mockk(), mockk(), "", mockk(), QueryUtxoJsonAdapter(), mockk(), mockk())
//
//        val host =
//            Host(0, "local", "/home/westbam/.local/bin/cardano-cli", "", "", "", 22, "", "/home/westbam/haskell", "")
//        val defaultNode =
//            Node(
//                0,
//                0,
//                null,
//                "",
//                "relay",
//                8,
//                "guild",
//                "127.0.0.1",
//                22,
//                12788,
//                0,
//                0,
//                0,
//                0,
//                0,
//                isDefault = true,
//                configFileId = 0
//            )
//        val hostConnection = HostConnection(host, defaultNode)
//        val socketPath = "--socket-path ${host.nodeHomePath}/${defaultNode.name}/db/socket"
//
//        val magicString = "--testnet-magic 141"
//        val moshi =
//            Moshi
//                .Builder()
//                .add(BigIntegerAdapter)
//                .add(OffsetDateTime::class.java, OffsetDateTimeAdapter())
//                .build()
//        val queryTipAdapter = moshi.adapter(QueryTip::class.java)
//        val protocolParamsAdapter = moshi.adapter(ProtocolParameters::class.java)
//        val protocolParamsJson =
//            hostConnection
//                .command("${host.cardanoCliPath} babbage query protocol-parameters $magicString $socketPath")
//                .trim()
//        hostConnection.commandWriteFile("/tmp/protocol-parameters-spam.json", protocolParamsJson)
//        val protocolParameters =
//            protocolParamsAdapter.fromJson(protocolParamsJson)
//                ?: throw IOException("Invalid protocol params!")
//
//        val blake2b256 = Blake2bDigest(256)
//
// //        for (x in 23903..29999) {
//        for (x in 0..1873) {
//            while (true) {
//                try {
//                    log.debug("Waiting for next block...")
//                    val queryTip =
//                        hostConnection
//                            .command("${host.cardanoCliPath} babbage query tip $magicString $socketPath")
//                            .trim()
//                    val block =
//                        queryTipAdapter.fromJson(queryTip)?.block
//                            ?: throw IOException("Couldn't parse query tip!")
//                    while (true) {
//                        Thread.sleep(1000)
//                        val qt =
//                            hostConnection
//                                .command("${host.cardanoCliPath} babbage query tip $magicString $socketPath")
//                                .trim()
//                        val nextBlock =
//                            queryTipAdapter.fromJson(qt)?.block
//                                ?: throw IOException("Couldn't parse query tip!")
//                        if (nextBlock > block) {
//                            log.debug("...$nextBlock")
//                            Thread.sleep(5000)
//                            break
//                        }
//                    }
//
//                    val start = x * 100L
//                    val end = start + 99L
//
//                    if (isRegistration) {
//                        log.debug("Registering keys $start..$end...")
//                    } else {
//                        log.debug("Un-registering keys $start..$end...")
//                    }
//
//                    for (i in start..end) {
//                        val bytes = longToBytes(i)
//                        blake2b256.reset()
//                        blake2b256.update(bytes, 0, bytes.size)
//                        val output = ByteArray(32)
//                        blake2b256.doFinal(output, 0)
//
//                        // generate payment keys
//                        val paymentSKey =
//                            """
//                |{
//                | "type": "PaymentSigningKeyShelley_ed25519",
//                | "description": "Payment Signing Key",
//                | "cborHex": "5820${output.toHexString()}"
//                | }
//                            """.trimMargin()
//                        File("/tmp/payment$i.skey").writeText(paymentSKey)
//                        hostConnection.command(
//                            "${host.cardanoCliPath} babbage key verification-key --signing-key-file /tmp/payment$i.skey --verification-key-file /tmp/payment$i.vkey"
//                        )
//
//                        // generate staking keys
//                        val stakingSKey =
//                            """
//                |{
//                | "type": "StakeSigningKeyShelley_ed25519",
//                | "description": "Stake Signing Key",
//                | "cborHex": "5820${output.toHexString()}"
//                | }
//                            """.trimMargin()
//                        File("/tmp/staking$i.skey").writeText(stakingSKey)
//                        hostConnection.command(
//                            "${host.cardanoCliPath} babbage key verification-key --signing-key-file /tmp/staking$i.skey --verification-key-file /tmp/staking$i.vkey"
//                        )
//
//                        // generate payment address
//                        val paymentAddress =
//                            hostConnection
//                                .command(
//                                    "${host.cardanoCliPath} babbage address build --payment-verification-key-file /tmp/payment$i.vkey --staking-verification-key-file /tmp/staking$i.vkey $magicString"
//                                ).trim()
//                        File("/tmp/payment$i.addr").writeText(paymentAddress)
//
//                        // generate staking address
//                        val stakingAddress =
//                            hostConnection
//                                .command(
//                                    "${host.cardanoCliPath} babbage stake-address build --staking-verification-key-file /tmp/staking$i.vkey $magicString"
//                                ).trim()
//                        File("/tmp/staking$i.addr").writeText(stakingAddress)
//
//                        // generate stake reg-cert
//                        hostConnection.command(
//                            "${host.cardanoCliPath} babbage stake-address registration-certificate --key-reg-deposit-amt ${protocolParameters.stakeAddressDeposit} --staking-verification-key-file /tmp/staking$i.vkey --out-file /tmp/staking$i.cert"
//                        )
//
//                        // generate stake dereg-cert
//                        hostConnection.command(
//                            "${host.cardanoCliPath} babbage stake-address deregistration-certificate --key-reg-deposit-amt ${protocolParameters.stakeAddressDeposit} --stake-verification-key-file /tmp/staking$i.vkey --out-file /tmp/staking$i.dereg-cert"
//                        )
//
//                        // generate delegation cert
//                        hostConnection.command(
//                            "${host.cardanoCliPath} babbage stake-address stake-delegation-certificate --stake-verification-key-file /tmp/staking$i.vkey --cold-verification-key-file /home/westbam/haskell/gpool.node.vkey --out-file /tmp/staking$i.deleg.cert"
//                        )
//                    }
//
//                    // 1. Create a transaction to dump EVERYTHING into
//                    var depositAndFees = BigInteger.ZERO
//                    var witnessCount = 0
//                    val transaction = StringBuilder()
//                    val certificates = StringBuilder()
//                    val signingKeys = StringBuilder()
//                    transaction.append("${host.cardanoCliPath} babbage transaction build-raw ")
//                    val feePayerAddress = File("/home/westbam/haskell/gfunds.payment.addr").readText().trim()
//                    val utxos =
//                        walletUtils.getUtxos(
//                            host,
//                            hostConnection,
//                            magicString,
//                            socketPath,
//                            "babbage",
//                            feePayerAddress
//                        )
//                    utxos.forEach { utxo ->
//                        transaction.append("--tx-in ${utxo.hash}#${utxo.ix} ")
//                    }
//                    log.debug("feePayerAccount balance: ${utxos.sumByBigInteger { it.lovelace }}")
//                    witnessCount++ // fee payer is a witness
//                    signingKeys.append("--signing-key-file /home/westbam/haskell/gfunds.payment.skey ")
//
//                    // initial dummy value to return change to the fee payer account.
//                    // We'll replace this with the actual change to return later
//                    transaction.append("--tx-out $feePayerAddress+$feePayerAccountBalance ")
//
//                    val queryTipString =
//                        hostConnection
//                            .command("${host.cardanoCliPath} babbage query tip $magicString $socketPath")
//                            .trim()
//                    val ttl =
//                        queryTipAdapter.fromJson(queryTipString)?.let { it.slot + 21600 }
//                            ?: -1
//                    transaction.append("--invalid-hereafter $ttl ")
//                    transaction.append("--fee 200000 ")
//
//                    for (i in start..end) {
//                        if (isRegistration) {
//                            // 2. Register staking addresses on the chain
// //                            depositAndFees += protocolParameters.stakeAddressDeposit
// //                            certificates.append("--certificate /tmp/staking$i.cert ")
//
//                            certificates.append("--certificate /tmp/staking$i.deleg.cert ")
//                        } else {
//                            // staking address is registered. We should *de* register it on chain as part of the transaction
//                            certificates.append("--certificate /tmp/staking$i.dereg-cert ")
//                        }
//                        witnessCount++ // the staking.skey is a witness
//                        signingKeys.append("--signing-key-file /tmp/staking$i.skey ")
//                    }
//
//                    // 8. Calculate fees
//                    transaction.append(certificates)
//                    transaction.append("--out-file /tmp/transaction-spam.txbody")
//                    hostConnection.command(transaction.toString())
//
//                    log.debug("depositAndFees: $depositAndFees")
//                    val feesString =
//                        hostConnection
//                            .command(
//                                "${host.cardanoCliPath} babbage transaction calculate-min-fee --tx-body-file /tmp/transaction-spam.txbody --protocol-params-file /tmp/protocol-parameters-spam.json --tx-in-count ${utxos.size} --tx-out-count 1 $magicString --witness-count $witnessCount --byron-witness-count 0"
//                            ).trim()
//                    val fees = feesString.split(" ")[0].toBigInteger()
//                    log.debug("fees: $fees")
//                    depositAndFees += fees
//                    log.debug("final depositAndFees: $depositAndFees")
//
//                    // 9. Create the transaction
//                    val change =
//                        utxos.sumByBigInteger { it.lovelace } - depositAndFees +
//                            if (!isRegistration) {
//                                // for a deregistration, we get the 2 ada deposit back as change
//                                protocolParameters.stakeAddressDeposit * (witnessCount - 1).toBigInteger()
//                            } else {
//                                BigInteger.ZERO
//                            }
//                    if (change < BigInteger.ONE) {
//                        throw IOException("Not enough funds to pay depositAndFees of $depositAndFees lovelace!")
//                    }
//
//                    val tokenChange = StringBuilder()
//                    utxos.toNativeAssetMap().forEach { (currency, amount) ->
//                        if (amount > BigInteger.ZERO) {
//                            tokenChange.append("+$amount $currency")
//                        }
//                    }
//
//                    val realTransaction =
//                        transaction
//                            .toString()
//                            .replace("--fee 200000 ", "--fee $fees ")
//                            .replace(
//                                "--tx-out $feePayerAddress+$feePayerAccountBalance ",
//                                "--tx-out '$feePayerAddress+$change$tokenChange' "
//                            )
//                    log.debug("StakeKey Transaction Command: $realTransaction")
//                    hostConnection.command(realTransaction)
//
//                    // 10. Sign the transaction
//                    hostConnection.command(
//                        "${host.cardanoCliPath} babbage transaction sign --tx-body-file /tmp/transaction-spam.txbody $signingKeys $magicString --out-file /tmp/transaction-spam.txsigned"
//                    )
//
//                    // 11. Submit the transaction
//                    hostConnection.command(
//                        "${host.cardanoCliPath} babbage transaction submit --tx-file /tmp/transaction-spam.txsigned $magicString $socketPath"
//                    )
//                    val txid =
//                        hostConnection.command(
//                            "${host.cardanoCliPath} babbage transaction txid --tx-body-file /tmp/transaction-spam.txbody"
//                        )
//
//                    println("Transaction ID: $txid")
//                    break
//                } catch (e: Throwable) {
//                    log.error("error occurred!", e)
//                }
//            }
//        }
//    }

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

    private fun bytesToLong(b: ByteArray): Long {
        var result: Long = 0
        for (i in 0 until Long.SIZE_BYTES) {
            result = result shl Byte.SIZE_BYTES
            result = result or (b[i] and 0xFF.toByte()).toLong()
        }
        return result
    }
}
