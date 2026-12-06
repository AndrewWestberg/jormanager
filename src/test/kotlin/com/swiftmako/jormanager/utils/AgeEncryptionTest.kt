package com.swiftmako.jormanager.utils

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.util.Base64
import kotlin.random.Random

class AgeEncryptionTest {
    companion object {
        // Real test vector generated with official `filippo.io/age` v1.4.0 (`age -p`, N = 2^18)
        private const val OFFICIAL_AGE_V1_4_PASSPHRASE = "CardanoPoolSecret!2026"
        private const val OFFICIAL_AGE_V1_4_PLAINTEXT = "hello from official filippo.io/age v1.4.0!\n"
        private const val OFFICIAL_AGE_V1_4_CIPHERTEXT_B64 =
            "YWdlLWVuY3J5cHRpb24ub3JnL3YxCi0+IHNjcnlwdCBMWnF1aHpjTldERWMwVm5YbktEejJnIDE4" +
                "CitrTXJtYVBLdUVKY1d6cWpKOEU4SGU5UDBMRlZtWEhoSk5nR2cwSmVNRUEKLS0tIGxjd0ZGa0hL" +
                "bllSczYrNFJuV1l1LytKanB3Rktvam5oTjJYclZIWXdEU0kKsf2POQJxUNCOKiWCed0Ks5IZPK9b" +
                "7XFLdO3+Z764s9UCmCWFDCxP+9LDmCRg/6Vkb241xgtktS4/ttHApYx5dyRpffj99G+mcI+L"
    }

    @Test
    fun `decrypts official filippo-io age v1_4_0 scrypt N=2^18 test vector and rejects wrong password`() {
        val ageBytes = Base64.getDecoder().decode(OFFICIAL_AGE_V1_4_CIPHERTEXT_B64)
        val decrypted = AgeEncryption.decryptScrypt(ageBytes, OFFICIAL_AGE_V1_4_PASSPHRASE)
        assertThat(decrypted.toString(Charsets.UTF_8)).isEqualTo(OFFICIAL_AGE_V1_4_PLAINTEXT)

        assertThrows<GeneralSecurityException> {
            AgeEncryption.decryptScrypt(ageBytes, "wrong-spending-password")
        }
    }

    @Test
    fun `produces standard age-encryption_org v1 scrypt header with work factor N at least 2^18 and round-trips`() {
        val passphrase = "spending-password-alpha-99"
        val plaintext = """{"type":"PaymentSigningKeyShelley_ed25519","cborHex":"5820deadbeef"}""".toByteArray(Charsets.UTF_8)

        val encrypted = AgeEncryption.encryptScrypt(plaintext, passphrase)

        val headerEndIndex = findHeaderEndOffset(encrypted)
        val headerText = String(encrypted, 0, headerEndIndex, Charsets.US_ASCII)
        val headerLines = headerText.trimEnd('\n').split('\n')

        assertThat(headerLines).hasSize(4)
        assertThat(headerLines[0]).isEqualTo("age-encryption.org/v1")
        assertThat(headerLines[1]).matches("^-> scrypt [A-Za-z0-9+/]{22} 18$")
        assertThat(headerLines[2]).matches("^[A-Za-z0-9+/]{43}$")
        assertThat(headerLines[3]).matches("^--- [A-Za-z0-9+/]{43}$")

        // Enforce N >= 2^18 guardrail
        assertThrows<IllegalArgumentException> {
            AgeEncryption.encryptScrypt(plaintext, passphrase, scryptLogN = 17)
        }

        val decrypted = AgeEncryption.decryptScrypt(encrypted, passphrase)
        assertThat(decrypted).isEqualTo(plaintext)

        assertThrows<GeneralSecurityException> {
            AgeEncryption.decryptScrypt(encrypted, "spending-password-alpha-98")
        }
    }

    @Test
    fun `handles STREAM chunk boundaries cleanly for 0B, 64KiB exact single chunk, 64KiB+1B, and multi-chunk payloads`() {
        val passphrase = "chunk-boundary-passphrase"
        val random = Random(42)

        // 1. Empty 0-byte stream: header + 16B payload nonce + 16B final chunk Poly1305 tag
        val emptyCipher = AgeEncryption.encryptScrypt(ByteArray(0), passphrase)
        val emptyHeaderLen = findHeaderEndOffset(emptyCipher)
        assertThat(emptyCipher.size - emptyHeaderLen).isEqualTo(16 + 16)
        assertThat(AgeEncryption.decryptScrypt(emptyCipher, passphrase)).isEmpty()

        // 2. Exact 64 KiB (65,536 bytes): MUST emit a single final chunk (no trailing empty 2nd chunk!)
        val exact64K = random.nextBytes(AgeEncryption.STREAM_CHUNK_SIZE)
        val exact64KCipher = AgeEncryption.encryptScrypt(exact64K, passphrase)
        val exactHeaderLen = findHeaderEndOffset(exact64KCipher)
        assertThat(exact64KCipher.size - exactHeaderLen).isEqualTo(16 + AgeEncryption.STREAM_CHUNK_SIZE + 16)
        assertThat(AgeEncryption.decryptScrypt(exact64KCipher, passphrase)).isEqualTo(exact64K)

        // 3. 64 KiB + 1 byte (65,537 bytes): 2 chunks -> 16B nonce + (65536 + 16) + (1 + 16)
        val overByOne = random.nextBytes(AgeEncryption.STREAM_CHUNK_SIZE + 1)
        val overByOneCipher = AgeEncryption.encryptScrypt(overByOne, passphrase)
        val overHeaderLen = findHeaderEndOffset(overByOneCipher)
        assertThat(overByOneCipher.size - overHeaderLen).isEqualTo(16 + (AgeEncryption.STREAM_CHUNK_SIZE + 16) + (1 + 16))
        assertThat(AgeEncryption.decryptScrypt(overByOneCipher, passphrase)).isEqualTo(overByOne)

        // 4. Multi-chunk streaming writes of irregular sizes (~150 KiB)
        val multiChunkPlain = random.nextBytes(150_123)
        val multiOut = ByteArrayOutputStream()
        AgeEncryption.newScryptEncryptingStream(multiOut, passphrase).use { stream ->
            var pos = 0
            for (step in listOf(1, 7, 512, 4096, 65536, 33333)) {
                if (pos >= multiChunkPlain.size) break
                val len = minOf(step, multiChunkPlain.size - pos)
                stream.write(multiChunkPlain, pos, len)
                pos += len
            }
            if (pos < multiChunkPlain.size) {
                stream.write(multiChunkPlain, pos, multiChunkPlain.size - pos)
            }
        }
        assertThat(AgeEncryption.decryptScrypt(multiOut.toByteArray(), passphrase)).isEqualTo(multiChunkPlain)
    }

    @Test
    fun `rejects tampered header MAC and tampered STREAM payload bytes`() {
        val passphrase = "integrity-check-pass"
        val ciphertext = AgeEncryption.encryptScrypt("top-secret-skey".toByteArray(), passphrase)

        // Flip a bit inside the header MAC base64 value (just before the header's final '\n')
        val headerEnd = findHeaderEndOffset(ciphertext)
        val tamperedHeader = ciphertext.copyOf()
        val macCharOffset = headerEnd - 2
        tamperedHeader[macCharOffset] =
            if (tamperedHeader[macCharOffset] == 'A'.code.toByte()) 'B'.code.toByte() else 'A'.code.toByte()
        assertThrows<Exception> {
            AgeEncryption.decryptScrypt(tamperedHeader, passphrase)
        }

        // Flip a bit in the last byte of the ChaCha20-Poly1305 tag
        val tamperedPayload = ciphertext.copyOf()
        tamperedPayload[tamperedPayload.lastIndex] = (tamperedPayload.last().toInt() xor 0x01).toByte()
        assertThrows<GeneralSecurityException> {
            AgeEncryption.decryptScrypt(tamperedPayload, passphrase)
        }
    }

    @Test
    fun `disambiguates duplicate tar entry names without overwriting or colliding with existing names`() {
        val disambiguated =
            TarArchiveWriter.disambiguateEntryNames(
                listOf(
                    "pool.itn.skey",
                    "pool.itn.skey",
                    "pool.itn-2.skey",
                    "pool.itn.skey",
                    "wallet.payment.skey-1700000000",
                    "wallet.payment.skey-1700000000",
                    "README",
                    "README",
                    "/unsafe/../nested/key.vkey",
                ),
            )

        assertThat(disambiguated)
            .containsExactly(
                "pool.itn.skey",
                "pool.itn-3.skey",
                "pool.itn-2.skey",
                "pool.itn-4.skey",
                "wallet.payment.skey-1700000000",
                "wallet.payment-2.skey-1700000000",
                "README",
                "README-2",
                "nested/key.vkey",
            ).inOrder()
    }

    @Test
    fun `writes USTAR and PAX tar archives extractable by TarArchiveWriter and system tar`(
        @TempDir tempDir: Path,
    ) {
        val longFileName = "very_long_pool_prefix_" + "x".repeat(95) + ".node.skey"
        val tarBytes =
            ByteArrayOutputStream().use { bos ->
                TarArchiveWriter(bos).use { tar ->
                    tar.writeEntry("pool.node.skey", """{"type":"StakePoolSigningKey_ed25519"}""".toByteArray())
                    tar.writeEntry(longFileName, """{"type":"LongNameSigningKey"}""".toByteArray())
                }
                bos.toByteArray()
            }

        val entries = TarArchiveWriter.readTarEntries(tarBytes)
        assertThat(entries.map { it.name }).containsExactly("pool.node.skey", longFileName).inOrder()
        assertThat(entries[0].mode).isEqualTo(384) // 0600
        assertThat(entries[0].content.toString(Charsets.UTF_8)).isEqualTo("""{"type":"StakePoolSigningKey_ed25519"}""")
        assertThat(entries[1].content.toString(Charsets.UTF_8)).isEqualTo("""{"type":"LongNameSigningKey"}""")

        // Verify extraction with OS `tar` if installed
        val tarBin = listOf("/bin/tar", "/usr/bin/tar").firstOrNull { Files.isExecutable(Path.of(it)) }
        if (tarBin != null) {
            val archivePath = tempDir.resolve("test.tar")
            val extractDir = tempDir.resolve("extracted")
            Files.createDirectories(extractDir)
            Files.write(archivePath, tarBytes)
            val proc =
                ProcessBuilder(tarBin, "-xf", archivePath.toString(), "-C", extractDir.toString())
                    .redirectErrorStream(true)
                    .start()
            val output = proc.inputStream.readAllBytes().toString(Charsets.UTF_8)
            assertWithMessage("tar -xf output: $output").that(proc.waitFor()).isEqualTo(0)
            assertThat(Files.readString(extractDir.resolve("pool.node.skey")))
                .isEqualTo("""{"type":"StakePoolSigningKey_ed25519"}""")
            assertThat(Files.readString(extractDir.resolve(longFileName)))
                .isEqualTo("""{"type":"LongNameSigningKey"}""")
        }
    }

    private fun findHeaderEndOffset(ageBytes: ByteArray): Int {
        val marker = "\n--- ".toByteArray(Charsets.US_ASCII)
        for (i in 0..(ageBytes.size - marker.size)) {
            if (ageBytes.sliceArray(i until i + marker.size).contentEquals(marker)) {
                val nlAfterMac = (i + marker.size until ageBytes.size).first { ageBytes[it] == '\n'.code.toByte() }
                return nlAfterMac + 1
            }
        }
        throw AssertionError("Could not find age header MAC line")
    }
}
