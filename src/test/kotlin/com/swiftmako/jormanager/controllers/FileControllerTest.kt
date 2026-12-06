package com.swiftmako.jormanager.controllers

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.jackson.JorManagerJackson
import com.swiftmako.jormanager.model.BackupRequest
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.utils.AgeEncryption
import com.swiftmako.jormanager.utils.TarArchiveWriter
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.converter.ByteArrayHttpMessageConverter
import org.springframework.http.converter.ResourceHttpMessageConverter
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException

class FileControllerTest {
    private val argon2PasswordEncoder = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()
    private val validPassword = "CorrectHorseBatteryStaple!42"
    private val passwordHash = requireNotNull(argon2PasswordEncoder.encode(validPassword))

    private fun buildMockMvc(controller: FileController): MockMvc =
        MockMvcBuilders
            .standaloneSetup(controller)
            .setMessageConverters(
                ByteArrayHttpMessageConverter(),
                ResourceHttpMessageConverter(),
                JacksonJsonHttpMessageConverter(JorManagerJackson.createJsonMapper()),
            ).build()

    @Test
    fun `POST jormanager_backup_tar_age exports encrypted key-only tar_age hiding filenames and decrypting skeys in memory`(
        @TempDir tempDir: Path,
    ) {
        val fileRepository = mockk<FileRepository>()
        val walletUtils = mockk<WalletUtils>()

        val paymentSkey = File(id = 1L, name = "ops.payment.skey", content = "deadbeef01")
        val deletedSkey = File(id = 2L, name = "old.staking.skey-1700000000", content = "deadbeef02")
        val poolVkey = File(id = 3L, name = "pool.node.vkey", content = """{"type":"StakePoolVerificationKey_ed25519","cborHex":"5820aaaa"}""")
        val configJson = File(id = 4L, name = "pool-config.json", content = """{"TraceBlockFetchDecisions":true}""")

        val cleartextPaymentSkey = """{"type":"PaymentSigningKeyShelley_ed25519","cborHex":"582011111111"}"""
        val cleartextDeletedSkey = """{"type":"StakeSigningKeyShelley_ed25519","cborHex":"582022222222"}"""

        every { fileRepository.findAll() } returns listOf(configJson, paymentSkey, poolVkey, deletedSkey)
        every { walletUtils.getSKeyContent(paymentSkey, validPassword) } returns cleartextPaymentSkey
        every { walletUtils.getSKeyContent(deletedSkey, validPassword) } returns cleartextDeletedSkey

        val controller = FileController(fileRepository, walletUtils, argon2PasswordEncoder, passwordHash)
        val mockMvc = buildMockMvc(controller)

        val mvcResult =
            mockMvc
                .perform(
                    post("/jormanager_backup.tar.age")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{"spendingPassword":"$validPassword"}"""),
                ).andExpect(status().isOk)
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_OCTET_STREAM_VALUE))
                .andExpect(
                    header().string(
                        HttpHeaders.CONTENT_DISPOSITION,
                        """attachment; filename="jormanager_backup.tar.age"""",
                    ),
                ).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn()

        val encryptedBytes = mvcResult.response.contentAsByteArray
        val rawLatin1 = String(encryptedBytes, Charsets.ISO_8859_1)

        // Starts with standard age v1 header + scrypt stanza with N=2^18
        assertThat(rawLatin1).startsWith("age-encryption.org/v1\n-> scrypt ")
        // Filenames and decrypted signing keys MUST NOT appear anywhere in the raw response stream
        assertThat(rawLatin1).doesNotContain("ops.payment.skey")
        assertThat(rawLatin1).doesNotContain("old.staking.skey")
        assertThat(rawLatin1).doesNotContain("pool.node.vkey")
        assertThat(rawLatin1).doesNotContain("pool-config.json")
        assertThat(rawLatin1).doesNotContain("582011111111")
        assertThat(rawLatin1).doesNotContain("582022222222")

        // Wrong password MUST fail decryption
        assertThrows<GeneralSecurityException> {
            AgeEncryption.decryptScrypt(encryptedBytes, "WrongPassword!99")
        }

        // Verified spending password decrypts cleanly to the USTAR archive containing only FileRepository entries
        val tarBytes = AgeEncryption.decryptScrypt(encryptedBytes, validPassword)
        val entries = TarArchiveWriter.readTarEntries(tarBytes)
        assertThat(entries.map { it.name })
            .containsExactly(
                "ops.payment.skey",
                "old.staking.skey-1700000000",
                "pool.node.vkey",
                "pool-config.json",
            ).inOrder()

        val contentByName = entries.associate { it.name to it.content.toString(Charsets.UTF_8) }
        assertThat(contentByName["ops.payment.skey"]).isEqualTo(cleartextPaymentSkey)
        assertThat(contentByName["old.staking.skey-1700000000"]).isEqualTo(cleartextDeletedSkey)
        assertThat(contentByName["pool.node.vkey"]).isEqualTo(poolVkey.content)
        assertThat(contentByName["pool-config.json"]).isEqualTo(configJson.content)

        verify(exactly = 1) { walletUtils.getSKeyContent(paymentSkey, validPassword) }
        verify(exactly = 1) { walletUtils.getSKeyContent(deletedSkey, validPassword) }

        verifyAgeCliDecryptionIfInstalled(tempDir, encryptedBytes, validPassword, contentByName)
    }

    @Test
    fun `disambiguates duplicate file_name entries instead of overwriting or failing with 500`() {
        val fileRepository = mockk<FileRepository>()
        val walletUtils = mockk<WalletUtils>()

        val itn1 = File(id = 10L, name = "pool.itn.skey", content = "aa11")
        val itn2 = File(id = 25L, name = "pool.itn.skey", content = "bb22")
        val existingItnDash2 = File(id = 30L, name = "pool.itn-2.skey", content = "cc33")
        val vkeyDup1 = File(id = 40L, name = "pool.itn.vkey", content = "vkey-first")
        val vkeyDup2 = File(id = 41L, name = "pool.itn.vkey", content = "vkey-second")

        every { fileRepository.findAll() } returns listOf(itn2, itn1, existingItnDash2, vkeyDup1, vkeyDup2)
        every { walletUtils.getSKeyContent(itn1, validPassword) } returns "decrypted-itn-1"
        every { walletUtils.getSKeyContent(itn2, validPassword) } returns "decrypted-itn-2"
        every { walletUtils.getSKeyContent(existingItnDash2, validPassword) } returns "decrypted-existing-dash-2"

        val controller = FileController(fileRepository, walletUtils, argon2PasswordEncoder, passwordHash)
        val encryptedBytes = controller.buildEncryptedBackupArchive(validPassword)
        val entries = TarArchiveWriter.readTarEntries(AgeEncryption.decryptScrypt(encryptedBytes, validPassword))

        assertThat(entries.map { it.name to it.content.toString(Charsets.UTF_8) })
            .containsExactly(
                "pool.itn.skey" to "decrypted-itn-1",
                "pool.itn-3.skey" to "decrypted-itn-2",
                "pool.itn-2.skey" to "decrypted-existing-dash-2",
                "pool.itn.vkey" to "vkey-first",
                "pool.itn-2.vkey" to "vkey-second",
            ).inOrder()
    }

    @Test
    fun `returns 401 JSON error on wrong or blank password and removes legacy GET zip endpoint`() {
        val fileRepository = mockk<FileRepository>(relaxed = true)
        val walletUtils = mockk<WalletUtils>(relaxed = true)
        val controller = FileController(fileRepository, walletUtils, argon2PasswordEncoder, passwordHash)
        val mockMvc = buildMockMvc(controller)

        mockMvc
            .perform(
                post("/jormanager_backup.tar.age")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"spendingPassword":"wrong-password"}"""),
            ).andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.code").value("INVALID_PASSWORD"))
            .andExpect(jsonPath("$.message").value("Invalid spending password!"))

        mockMvc
            .perform(
                post("/jormanager_backup.tar.age")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"spendingPassword":"   "}"""),
            ).andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.code").value("INVALID_PASSWORD"))

        verify(exactly = 0) { fileRepository.findAll() }
        verify(exactly = 0) { walletUtils.getSKeyContent(any(), any()) }

        // Legacy plaintext ZIP token endpoint MUST NOT exist
        mockMvc
            .perform(get("/jormanager_backup.zip").param("token", "abc"))
            .andExpect(status().isNotFound)

        // BackupRequest.toString() MUST redact the spending password
        assertThat(BackupRequest(validPassword).toString()).doesNotContain(validPassword)
        assertThat(BackupRequest(validPassword).toString()).contains("************")
    }

    @Test
    fun `returns sanitized 500 JSON error when key decryption fails unexpectedly without leaking password`() {
        val fileRepository = mockk<FileRepository>()
        val walletUtils = mockk<WalletUtils>()
        val brokenSkey = File(id = 7L, name = "corrupt.payment.skey", content = "deadbeef")

        every { fileRepository.findAll() } returns listOf(brokenSkey)
        every { walletUtils.getSKeyContent(brokenSkey, validPassword) } throws IllegalStateException("Corrupt ciphertext")

        val controller = FileController(fileRepository, walletUtils, argon2PasswordEncoder, passwordHash)
        val mockMvc = buildMockMvc(controller)

        val body =
            mockMvc
                .perform(
                    post("/jormanager_backup.tar.age")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{"spendingPassword":"$validPassword"}"""),
                ).andExpect(status().isInternalServerError)
                .andExpect(jsonPath("$.code").value("BACKUP_FAILED"))
                .andExpect(jsonPath("$.message").value("Failed to generate key backup archive."))
                .andReturn()
                .response
                .contentAsString

        assertThat(body).doesNotContain(validPassword)
    }

    private fun verifyAgeCliDecryptionIfInstalled(
        tempDir: Path,
        encryptedBytes: ByteArray,
        passphrase: String,
        expectedEntries: Map<String, String>,
    ) {
        val ageBin =
            listOf("/usr/bin/age", "/usr/local/bin/age", "/tmp/bin/age")
                .firstOrNull { Files.isExecutable(Path.of(it)) }
                ?: return
        val pythonBin =
            listOf("/usr/bin/python3", "/usr/local/bin/python3")
                .firstOrNull { Files.isExecutable(Path.of(it)) }
                ?: return
        val tarBin =
            listOf("/bin/tar", "/usr/bin/tar")
                .firstOrNull { Files.isExecutable(Path.of(it)) }
                ?: return

        val archiveFile = tempDir.resolve("jormanager_backup.tar.age")
        val decryptedTar = tempDir.resolve("jormanager_backup.tar")
        val extractDir = tempDir.resolve("extracted")
        Files.createDirectories(extractDir)
        Files.write(archiveFile, encryptedBytes)

        val ptyHelperScript =
            """
            import fcntl, os, pty, select, subprocess, sys, termios
            age_bin, in_file, out_file, pw = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
            master, slave = pty.openpty()
            def preexec():
                os.setsid()
                fcntl.ioctl(slave, termios.TIOCSCTTY, 0)
            proc = subprocess.Popen(
                [age_bin, "-d", "-o", out_file, in_file],
                stdin=slave, stdout=slave, stderr=slave,
                preexec_fn=preexec, close_fds=True,
            )
            os.close(slave)
            sent = False
            buf = b""
            while True:
                r, _, _ = select.select([master], [], [], 0.1)
                if r:
                    try:
                        chunk = os.read(master, 4096)
                    except OSError:
                        break
                    if not chunk:
                        break
                    buf += chunk
                    if not sent and b":" in buf:
                        os.write(master, (pw + "\n").encode("utf-8"))
                        sent = True
                elif proc.poll() is not None:
                    break
            os.close(master)
            rc = proc.wait()
            sys.stdout.buffer.write(buf)
            sys.exit(rc)
            """.trimIndent()

        // 1. Wrong password MUST be rejected by `age -d`
        val wrongProc =
            ProcessBuilder(
                pythonBin,
                "-c",
                ptyHelperScript,
                ageBin,
                archiveFile.toString(),
                tempDir.resolve("wrong.tar").toString(),
                "WrongSpendingPassword!00",
            ).redirectErrorStream(true)
                .start()
        val wrongOut = wrongProc.inputStream.readAllBytes().toString(Charsets.UTF_8)
        assertWithMessage("Expected age -d to reject wrong password, output: $wrongOut")
            .that(wrongProc.waitFor())
            .isNotEqualTo(0)

        // 2. Valid spending password MUST decrypt cleanly via `age -d` and extract via `tar -xf`
        val okProc =
            ProcessBuilder(
                pythonBin,
                "-c",
                ptyHelperScript,
                ageBin,
                archiveFile.toString(),
                decryptedTar.toString(),
                passphrase,
            ).redirectErrorStream(true)
                .start()
        val okOut = okProc.inputStream.readAllBytes().toString(Charsets.UTF_8)
        assertWithMessage("age -d failed with valid password: $okOut").that(okProc.waitFor()).isEqualTo(0)

        val tarProc =
            ProcessBuilder(tarBin, "-xf", decryptedTar.toString(), "-C", extractDir.toString())
                .redirectErrorStream(true)
                .start()
        val tarOut = tarProc.inputStream.readAllBytes().toString(Charsets.UTF_8)
        assertWithMessage("tar -xf failed: $tarOut").that(tarProc.waitFor()).isEqualTo(0)

        for ((name, expectedContent) in expectedEntries) {
            assertThat(Files.readString(extractDir.resolve(name))).isEqualTo(expectedContent)
        }
    }
}
