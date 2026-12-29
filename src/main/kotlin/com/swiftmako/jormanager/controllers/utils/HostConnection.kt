package com.swiftmako.jormanager.controllers.utils

import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.ignoreExceptions
import io.ktor.utils.io.pool.ObjectPool
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SSHRuntimeException
import net.schmizz.sshj.xfer.FileSystemFile
import okio.BufferedSource
import okio.buffer
import okio.sink
import okio.source
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Matcher
import java.util.regex.Pattern

class HostConnection(
    private val host: Host,
    private val defaultNode: Node? = null
) {
    private val log by lazy { LoggerFactory.getLogger("HostConnection") }
    private var injectedPool: ObjectPool<SSHClient>? = null
    private var sudoBinary: String = "sudo"
    private var localCommandTimeoutSecs: Long = 60L

    internal constructor(
        host: Host,
        defaultNode: Node? = null,
        clientPool: ObjectPool<SSHClient>? = null,
        localSudoBinary: String = "sudo",
        localCommandTimeoutSecs: Long = 60L,
    ) : this(host, defaultNode) {
        this.injectedPool = clientPool
        this.sudoBinary = localSudoBinary
        this.localCommandTimeoutSecs = localCommandTimeoutSecs
    }

    private val sshClientPool: ObjectPool<SSHClient> by lazy {
        injectedPool ?: SSHClientPool.getInstance(host)
    }

    fun pinnedSshFingerprint(): String? =
        if (host.isRemote) {
            (sshClientPool as? SSHClientPool)?.pinnedFingerprint()
        } else {
            null
        }

    val hasSystemd: Boolean by lazy {
        command("ps --no-headers -o comm 1").trim() == "systemd"
    }

    fun commandFileExists(filePath: String): Boolean =
        if (host.isRemote) {
            command("if test -e $filePath; then echo true; fi").trim().toBoolean()
        } else {
            File(filePath).exists()
        }

    fun command(command: String): String {
        val commandList = mutableListOf<String>()
        val m: Matcher = Pattern.compile("([^']\\S*|'.+?')\\s*").matcher(command)
        while (m.find()) {
            commandList.add(m.group(1))
        }
        return command(commandList)
    }

    fun command(command: List<String>): String =
        if (host.isRemote) {
            remoteCommand(command)
        } else {
            localCommand(command)
        }

    /** Execute literal arguments, including on SSH where the remote shell otherwise splits them. */
    fun commandArgs(args: List<String>): String = if (host.isRemote) remoteCommand(args.map { "'${it.replace("'", "'\\''")}'" }) else localCommand(args)

    fun bashCommand(
        command: String,
        timeoutSecs: Long = 5L
    ): String =
        if (host.isRemote) {
            remoteBashCommand(command, timeoutSecs)
        } else {
            localBashCommand(command, timeoutSecs)
        }

    private fun awaitProcessOutput(
        process: Process,
        command: String,
        timeoutSecs: Long,
        readStdout: Boolean = true,
    ): Pair<String, String> {
        val stdoutRef = AtomicReference("")
        val stderrRef = AtomicReference("")
        val stdoutThread =
            if (readStdout) {
                Thread.ofVirtual().start {
                    stdoutRef.set(
                        runCatching {
                            process.inputStream
                                .source()
                                .buffer()
                                .use { it.readUtf8() }
                        }.getOrDefault(""),
                    )
                }
            } else {
                null
            }
        val stderrThread =
            Thread.ofVirtual().start {
                stderrRef.set(
                    runCatching {
                        process.errorStream
                            .source()
                            .buffer()
                            .use { it.readUtf8() }
                    }.getOrDefault(""),
                )
            }
        val finished = process.waitFor(timeoutSecs, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(2, TimeUnit.SECONDS)
            stdoutThread?.join(1_000)
            stderrThread.join(1_000)
            throw RuntimeException("Command '$command' timed out after ${timeoutSecs}s")
        }
        stdoutThread?.join(5_000)
        stderrThread.join(5_000)
        return stdoutRef.get() to stderrRef.get()
    }

    private fun localBashCommand(
        command: String,
        timeoutSecs: Long
    ): String {
        try {
            val process =
                ProcessBuilder(
                    "/bin/bash",
                    "-c",
                    command
                ).start()
            val (output, errorOutput) = awaitProcessOutput(process, command, timeoutSecs)
            if (process.exitValue() != 0) {
                throw RuntimeException("Command '$command' exited with code ${process.exitValue()}: $errorOutput")
            }
            return output
        } catch (e: Throwable) {
            throw RuntimeException("Local command failed!", e)
        }
    }

    private fun remoteBashCommand(
        command: String,
        timeoutSecs: Long
    ): String {
        lateinit var output: String
        lateinit var errorOutput: String
        lateinit var ssh: SSHClient

        try {
            ssh = sshClientPool.borrow()
            ssh.startSession().use { session ->
                session.exec(command).use { cmd ->
                    output =
                        cmd.inputStream
                            .source()
                            .buffer()
                            .use { it.readUtf8() }
                    errorOutput =
                        cmd.errorStream
                            .source()
                            .buffer()
                            .use { it.readUtf8() }
                    cmd.join(timeoutSecs, TimeUnit.SECONDS)
                    if (cmd.exitStatus != 0) {
                        throw SSHRuntimeException("Command '$command' exited with code ${cmd.exitStatus}: ${cmd.exitErrorMessage}, $errorOutput")
                    }
                }
            }
        } catch (e: Throwable) {
            if (e is SSHRuntimeException) {
                throw e
            }
            throw SSHRuntimeException("Error communicating with remote server!", e)
        } finally {
            ignoreExceptions { sshClientPool.recycle(ssh) }
        }
        return output
    }

    fun sudoCommand(
        command: String,
        sudoPassword: String?
    ): String {
        val commandList = mutableListOf<String>()
        val m: Matcher = Pattern.compile("([^']\\S*|'.+?')\\s*").matcher(command)
        while (m.find()) {
            commandList.add(m.group(1))
        }
        return sudoCommand(commandList, sudoPassword)
    }

    fun sudoCommand(
        command: List<String>,
        sudoPassword: String?
    ): String =
        if (host.isRemote) {
            remoteSudoCommand(command, sudoPassword)
        } else {
            localSudoCommand(command, sudoPassword)
        }

    private fun remoteCommand(c: List<String>): String {
        lateinit var output: String
        lateinit var errorOutput: String
        lateinit var ssh: SSHClient

        val command = c.joinToString(" ").trim()
        try {
            ssh = sshClientPool.borrow()
            ssh.startSession().use { session ->
                session.exec(command).use { cmd ->
                    output =
                        cmd.inputStream
                            .source()
                            .buffer()
                            .use { it.readUtf8() }
                    errorOutput =
                        cmd.errorStream
                            .source()
                            .buffer()
                            .use { it.readUtf8() }
                    cmd.join(5, TimeUnit.SECONDS)
                    if (cmd.exitStatus != 0) {
                        throw SSHRuntimeException("Command '$command' exited with code ${cmd.exitStatus}: ${cmd.exitErrorMessage}, $errorOutput")
                    }
                }
            }
        } catch (e: Throwable) {
            if (e is SSHRuntimeException) {
                throw e
            }
            throw SSHRuntimeException("Error communicating with remote server!", e)
        } finally {
            ignoreExceptions { sshClientPool.recycle(ssh) }
        }
        return output
    }

    private fun remoteSudoCommand(
        c: List<String>,
        sudoPassword: String?
    ): String {
        lateinit var output: String
        lateinit var errorOutput: String
        var ssh: SSHClient? = null
        val normalizedArgs = c.map { posixQuote(unquoteSingleQuoted(it)) }.joinToString(" ").trim()
        val hasPassword = !sudoPassword.isNullOrBlank()
        val command =
            if (hasPassword) {
                "sudo -S -k -p '' -- $normalizedArgs"
            } else {
                "sudo -n -- $normalizedArgs"
            }
        try {
            val borrowed = sshClientPool.borrow()
            ssh = borrowed
            borrowed.startSession().use { session ->
                session.exec(command).use { cmd ->
                    if (!sudoPassword.isNullOrBlank()) {
                        ignoreExceptions {
                            cmd.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                                writer.write(sudoPassword)
                                writer.write("\n")
                                writer.flush()
                            }
                        }
                    } else {
                        ignoreExceptions { cmd.outputStream.close() }
                    }
                    output =
                        cmd.inputStream
                            .source()
                            .buffer()
                            .use { it.readUtf8() }
                    errorOutput =
                        cmd.errorStream
                            .source()
                            .buffer()
                            .use { it.readUtf8() }
                    cmd.join(10, TimeUnit.SECONDS)
                    if (cmd.exitStatus != 0) {
                        val safeError = redactSecret(errorOutput, sudoPassword)
                        val safeExitMsg = redactSecret(cmd.exitErrorMessage.orEmpty(), sudoPassword)
                        throw SSHRuntimeException(
                            "Command '$command' exited with code ${cmd.exitStatus}: $safeExitMsg, $safeError"
                        )
                    }
                }
            }
        } catch (e: Throwable) {
            if (e is HostKeyMismatchException) {
                throw e
            }
            val safeDetail = redactSecret(e.message.orEmpty(), sudoPassword)
            val chainClean =
                sudoPassword.isNullOrBlank() ||
                    generateSequence<Throwable>(e) { it.cause }.none { it.message?.contains(sudoPassword) == true }
            if (e is SSHRuntimeException && chainClean) {
                throw SSHRuntimeException("Remote sudo command failed: $safeDetail", e)
            }
            if (safeDetail.isNotBlank()) {
                throw SSHRuntimeException("Remote sudo command failed: $safeDetail")
            }
            throw SSHRuntimeException("Remote sudo command failed!")
        } finally {
            ssh?.let { client -> ignoreExceptions { sshClientPool.recycle(client) } }
        }
        return output
    }

    private fun localCommand(c: List<String>): String {
        lateinit var commandList: List<String>
        val command = c.joinToString(" ").trim()
        val redirectIndex = c.lastIndexOf(">>")
        var redirectAppendFile = ""
        if (redirectIndex > -1) {
            redirectAppendFile = c[redirectIndex + 1]
            commandList = c.subList(0, redirectIndex)
        } else {
            commandList = c
        }
        commandList = commandList.map { clause -> unquoteSingleQuoted(clause) }
        try {
            val process =
                ProcessBuilder(commandList)
                    .also {
                        if (redirectAppendFile.isNotBlank()) {
                            it.redirectOutput(ProcessBuilder.Redirect.appendTo(File(redirectAppendFile)))
                        }
                    }.start()
            val (output, errorOutput) =
                awaitProcessOutput(
                    process = process,
                    command = command,
                    timeoutSecs = localCommandTimeoutSecs,
                    readStdout = redirectAppendFile.isBlank(),
                )
            if (process.exitValue() != 0) {
                throw RuntimeException("Command '$command' exited with code ${process.exitValue()}: $errorOutput")
            }
            return output
        } catch (e: Throwable) {
            throw RuntimeException("Local command failed!", e)
        }
    }

    private fun localSudoCommand(
        c: List<String>,
        sudoPassword: String?
    ): String {
        val rawArgs: List<String>
        val command = c.joinToString(" ").trim()
        val redirectIndex = c.lastIndexOf(">>")
        var redirectAppendFile = ""
        if (redirectIndex > -1) {
            redirectAppendFile = c[redirectIndex + 1]
            rawArgs = c.subList(0, redirectIndex)
        } else {
            rawArgs = c
        }
        val normalizedArgs = rawArgs.map { clause -> unquoteSingleQuoted(clause) }
        val hasPassword = !sudoPassword.isNullOrBlank()
        val commandList =
            if (hasPassword) {
                listOf(sudoBinary, "-S", "-k", "-p", "", "--") + normalizedArgs
            } else {
                listOf(sudoBinary, "-n", "--") + normalizedArgs
            }
        try {
            val process =
                ProcessBuilder(commandList)
                    .also {
                        if (redirectAppendFile.isNotBlank()) {
                            it.redirectOutput(ProcessBuilder.Redirect.appendTo(File(redirectAppendFile)))
                        }
                    }.start()
            if (!sudoPassword.isNullOrBlank()) {
                ignoreExceptions {
                    process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                        writer.write(sudoPassword)
                        writer.write("\n")
                        writer.flush()
                    }
                }
            } else {
                ignoreExceptions { process.outputStream.close() }
            }

            val (output, errorOutput) =
                awaitProcessOutput(
                    process = process,
                    command = command,
                    timeoutSecs = minOf(localCommandTimeoutSecs, 30L),
                    readStdout = redirectAppendFile.isBlank(),
                )
            if (process.exitValue() != 0) {
                val safeError = redactSecret(errorOutput, sudoPassword)
                throw RuntimeException("Command '$command' exited with code ${process.exitValue()}: $safeError")
            }
            return output
        } catch (e: Throwable) {
            val safeMessage = redactSecret(e.message.orEmpty(), sudoPassword)
            throw RuntimeException("Local sudo command failed: $safeMessage")
        }
    }

    fun commandGetFileBufferedSource(fileName: String): BufferedSource =
        if (host.isRemote) {
            remoteCommandGetFileBufferedSource(fileName)
        } else {
            localCommandGetFileBufferedSource(fileName)
        }

    private fun remoteCommandGetFileBufferedSource(fileName: String): BufferedSource {
        lateinit var ssh: SSHClient
        try {
            ssh = sshClientPool.borrow()
            ssh.newSCPFileTransfer().download(fileName, "/tmp/jm_scp_download_file.tmp")
            return localCommandGetFileBufferedSource("/tmp/jm_scp_download_file.tmp")
        } catch (e: Throwable) {
            if (e is SSHRuntimeException) {
                throw e
            }
            throw SSHRuntimeException("Error communicating with remote server!", e)
        } finally {
            ignoreExceptions {
                File("/tmp/jm_scp_download_file.tmp").delete()
            }
            ignoreExceptions { sshClientPool.recycle(ssh) }
        }
    }

    private fun localCommandGetFileBufferedSource(fileName: String): BufferedSource = File(fileName).source().buffer()

    fun commandReadFile(fileName: String): String =
        if (host.isRemote) {
            remoteCommandReadFile(fileName)
        } else {
            localCommandReadFile(fileName)
        }

    private fun localCommandReadFile(fileName: String): String = File(fileName).source().buffer().use { it.readUtf8() }

    private fun remoteCommandReadFile(fileName: String): String {
        lateinit var ssh: SSHClient
        val staging = Files.createTempFile("jormanager-download-", ".tmp")
        try {
            ssh = sshClientPool.borrow()
            ssh.newSCPFileTransfer().download(fileName, staging.toString())
            return localCommandReadFile(staging.toString())
        } catch (e: Throwable) {
            if (e is SSHRuntimeException) {
                throw e
            }
            throw SSHRuntimeException("Error communicating with remote server!", e)
        } finally {
            Files.deleteIfExists(staging)
            ignoreExceptions { sshClientPool.recycle(ssh) }
        }
    }

    fun commandWriteFile(
        fileName: String,
        content: String
    ): String {
        command("touch $fileName")
        command("chmod u+w $fileName")
        command("truncate -s 0 $fileName")
        if (host.isRemote) {
            remoteCommandWriteFile(fileName, content)
        } else {
            localCommandWriteFile(fileName, content)
        }
        return ""
    }

    /** Create a private, unique signing-key file without exposing it through shared SCP staging. */
    fun commandWriteSecret(
        fileName: String,
        content: String
    ) {
        require(
            Regex("/tmp/[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)?").matches(fileName) &&
                !fileName.split('/').contains("..")
        ) { "Unsafe secret file path" }
        if (!host.isRemote) {
            val path = java.nio.file.Path
                .of(fileName)
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            try {
                Files.writeString(path, content)
            } catch (error: Throwable) {
                Files.deleteIfExists(path)
                throw error
            }
            return
        }
        val staging = Files.createTempFile("jormanager-secret-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        var ssh: SSHClient? = null
        var created = false
        try {
            Files.writeString(staging, content)
            bashCommand("umask 077; set -C; : > '$fileName'")
            created = true
            ssh = sshClientPool.borrow()
            ssh.newSCPFileTransfer().upload(FileSystemFile(staging.toFile()), fileName)
            command(listOf("chmod", "600", fileName))
        } catch (error: Throwable) {
            if (created) ignoreExceptions { command(listOf("rm", "-f", fileName)) }
            throw error
        } finally {
            Files.deleteIfExists(staging)
            ssh?.let { client -> ignoreExceptions { sshClientPool.recycle(client) } }
        }
    }

    private fun localCommandWriteFile(
        fileName: String,
        content: String
    ) {
        File(fileName).sink().buffer().use { it.writeUtf8(content) }
    }

    private fun remoteCommandWriteFile(
        fileName: String,
        content: String
    ) {
        lateinit var ssh: SSHClient
        val staging = Files.createTempFile("jormanager-upload-", ".tmp")
        try {
            ssh = sshClientPool.borrow()
            localCommandWriteFile(staging.toString(), content)
            ssh.newSCPFileTransfer().upload(FileSystemFile(staging.toFile()), fileName)
        } catch (e: Throwable) {
            if (e is SSHRuntimeException) {
                throw e
            }
            throw SSHRuntimeException("Error communicating with remote server!", e)
        } finally {
            Files.deleteIfExists(staging)
            ignoreExceptions { sshClientPool.recycle(ssh) }
        }
    }

    fun sudoCommandWriteFile(
        fileName: String,
        content: String,
        sudoPassword: String?
    ): String {
        val tempFileName = "/tmp/jormanager-${UUID.randomUUID()}.tmp"
        var moved = false
        try {
            commandWriteFile(tempFileName, content)
            commandArgs(listOf("chmod", "644", tempFileName))
            sudoCommand(listOf("chown", "root:root", tempFileName), sudoPassword)
            sudoCommand(listOf("mv", "-f", tempFileName, fileName), sudoPassword)
            moved = true
            return ""
        } finally {
            if (!moved) {
                val cleanedAsUser = runCatching { commandArgs(listOf("rm", "-f", tempFileName)) }.isSuccess
                if (!cleanedAsUser) {
                    ignoreExceptions { sudoCommand(listOf("rm", "-f", tempFileName), sudoPassword) }
                }
            }
        }
    }

    companion object {
        internal fun unquoteSingleQuoted(token: String): String =
            if (token.length >= 2 && token.startsWith('\'') && token.endsWith('\'')) {
                token.substring(1, token.length - 1).replace("'\\''", "'")
            } else {
                token
            }

        internal fun posixQuote(token: String): String =
            if (token.isNotEmpty() && token.all { it.isLetterOrDigit() || it in "_./:-=@+" }) {
                token
            } else {
                "'${token.replace("'", "'\\''")}'"
            }

        internal fun redactSecret(
            text: String,
            secret: String?
        ): String =
            if (secret.isNullOrBlank()) {
                text
            } else {
                text.replace(secret, "[REDACTED]")
            }
    }
}
