package com.swiftmako.jormanager.controllers

import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.BackupRequest
import com.swiftmako.jormanager.model.CardanoNodeConfig
import com.swiftmako.jormanager.model.File
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.utils.AgeEncryption
import com.swiftmako.jormanager.utils.TarArchiveWriter
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.config.ConfigurableBeanFactory.SCOPE_SINGLETON
import org.springframework.context.annotation.Scope
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.CacheControl
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.messaging.handler.annotation.MessageMapping
import org.springframework.messaging.handler.annotation.SendTo
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import java.io.ByteArrayOutputStream

@Controller
@Scope(SCOPE_SINGLETON)
class FileController
    @Autowired
    constructor(
        private val fileRepository: FileRepository,
        private val walletUtils: WalletUtils,
        private val argon2PasswordEncoder: Argon2PasswordEncoder,
        @param:Value("\${jormanager.spendingpassword}") private val spendingPasswordHash: String,
    ) {
        private val log by lazy { KotlinLogging.logger("FileController") }

        @MessageMapping("/file_options")
        @SendTo("/topic/messages")
        fun getFiles(): SocketResponse<List<File>> {
            val files =
                fileRepository.findAll().map { file ->
                    val minNodeVersion =
                        if (file.name.endsWith("config.json", ignoreCase = true)) {
                            runCatching { CardanoNodeConfig.parse(file.content).minNodeVersion }.getOrNull()
                        } else {
                            null
                        }
                    File(value = file.id!!, text = file.name, minNodeVersion = minNodeVersion)
                }
            return SocketResponse.Success(type = "file_options", data = files)
        }

        @PostMapping("/jormanager_backup.tar.age")
        fun downloadBackup(
            @RequestBody request: BackupRequest,
        ): ResponseEntity<Any> {
            val spendingPassword = request.spendingPassword
            if (spendingPassword.isBlank() || !argon2PasswordEncoder.matches(spendingPassword, spendingPasswordHash)) {
                return jsonErrorResponse(
                    status = HttpStatus.UNAUTHORIZED,
                    code = "INVALID_PASSWORD",
                    message = "Invalid spending password!",
                )
            }

            return try {
                val encryptedArchiveBytes = buildEncryptedBackupArchive(spendingPassword)
                ResponseEntity
                    .ok()
                    .cacheControl(CacheControl.noStore())
                    .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition
                            .attachment()
                            .filename(BACKUP_ARCHIVE_FILENAME)
                            .build()
                            .toString(),
                    ).contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .contentLength(encryptedArchiveBytes.size.toLong())
                    .body(ByteArrayResource(encryptedArchiveBytes))
            } catch (e: IllegalArgumentException) {
                if (e.message?.contains("Invalid spending password", ignoreCase = true) == true) {
                    jsonErrorResponse(
                        status = HttpStatus.UNAUTHORIZED,
                        code = "INVALID_PASSWORD",
                        message = "Invalid spending password!",
                    )
                } else {
                    log.error { "Key backup export failed with invalid state (${e::class.simpleName})" }
                    jsonErrorResponse(
                        status = HttpStatus.INTERNAL_SERVER_ERROR,
                        code = "BACKUP_FAILED",
                        message = "Failed to generate key backup archive.",
                    )
                }
            } catch (e: Exception) {
                // Never log spendingPassword or key material; record only exception type for diagnostics.
                log.error { "Key backup export failed (${e::class.simpleName})" }
                jsonErrorResponse(
                    status = HttpStatus.INTERNAL_SERVER_ERROR,
                    code = "BACKUP_FAILED",
                    message = "Failed to generate key backup archive.",
                )
            }
        }

        internal fun buildEncryptedBackupArchive(
            spendingPassword: String,
            scryptLogN: Int = AgeEncryption.DEFAULT_SCRYPT_LOG_N,
        ): ByteArray {
            val orderedFiles =
                fileRepository
                    .findAll()
                    .withIndex()
                    .sortedWith(
                        compareBy<IndexedValue<com.swiftmako.jormanager.entities.File>> { it.value.id == null }
                            .thenBy { it.value.id }
                            .thenBy { it.index },
                    ).map { it.value }

            val entryNames = TarArchiveWriter.disambiguateEntryNames(orderedFiles.map { it.name })

            return ByteArrayOutputStream().use { encryptedOut ->
                AgeEncryption
                    .newScryptEncryptingStream(
                        sink = encryptedOut,
                        passphrase = spendingPassword,
                        scryptLogN = scryptLogN,
                    ).use { ageOut ->
                        TarArchiveWriter(ageOut).use { tarWriter ->
                            orderedFiles.forEachIndexed { index, file ->
                                val contentText =
                                    if (file.name.matches(SKEY_REGEX)) {
                                        walletUtils.getSKeyContent(file, spendingPassword)
                                    } else {
                                        file.content
                                    }
                                val contentBytes = contentText.toByteArray(Charsets.UTF_8)
                                try {
                                    tarWriter.writeEntry(name = entryNames[index], content = contentBytes)
                                } finally {
                                    contentBytes.fill(0)
                                }
                            }
                        }
                    }
                encryptedOut.toByteArray()
            }
        }

        private fun jsonErrorResponse(
            status: HttpStatus,
            code: String,
            message: String,
        ): ResponseEntity<Any> =
            ResponseEntity
                .status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(mapOf("code" to code, "message" to message))

        companion object {
            const val BACKUP_ARCHIVE_FILENAME = "jormanager_backup.tar.age"
            private val SKEY_REGEX = Regex(".*\\.skey(-\\d+)?")
        }
    }
