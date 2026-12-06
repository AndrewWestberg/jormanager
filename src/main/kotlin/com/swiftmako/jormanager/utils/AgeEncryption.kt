package com.swiftmako.jormanager.utils

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.SCrypt
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Pure-JVM implementation of the standard `age-encryption.org/v1` format using the `scrypt`
 * recipient stanza (`N >= 2^18`, `r = 8`, `p = 1`) and `ChaCha20-Poly1305` 64 KiB STREAM payload
 * encryption (https://c2sp.org/age).
 */
object AgeEncryption {
    const val DEFAULT_SCRYPT_LOG_N: Int = 18
    const val MIN_SCRYPT_LOG_N: Int = 18
    const val MAX_SCRYPT_LOG_N: Int = 22
    const val STREAM_CHUNK_SIZE: Int = 64 * 1024

    private const val FILE_KEY_BYTES = 16
    private const val SCRYPT_SALT_BYTES = 16
    private const val PAYLOAD_NONCE_BYTES = 16
    private const val AEAD_KEY_BYTES = 32
    private const val AEAD_NONCE_BYTES = 12
    private const val AEAD_TAG_BITS = 128
    private const val AEAD_TAG_BYTES = AEAD_TAG_BITS / 8
    private const val SCRYPT_R = 8
    private const val SCRYPT_P = 1

    private const val HEADER_VERSION_LINE = "age-encryption.org/v1"
    private val SCRYPT_SALT_LABEL = "age-encryption.org/v1/scrypt".toByteArray(Charsets.US_ASCII)
    private val HKDF_HEADER_INFO = "header".toByteArray(Charsets.US_ASCII)
    private val HKDF_PAYLOAD_INFO = "payload".toByteArray(Charsets.US_ASCII)
    private val UNPADDED_BASE64_ENCODER: Base64.Encoder = Base64.getEncoder().withoutPadding()
    private val SECURE_RANDOM = SecureRandom()
    private val SCRYPT_DERIVATION_LOCK = Any()

    /**
     * Creates a streaming [OutputStream] that encrypts all written bytes in standard
     * `age-encryption.org/v1` (`scrypt` + `ChaCha20-Poly1305`) format to [sink].
     *
     * Callers MUST close the returned stream so the final authenticated STREAM chunk is emitted.
     */
    fun newScryptEncryptingStream(
        sink: OutputStream,
        passphrase: String,
        scryptLogN: Int = DEFAULT_SCRYPT_LOG_N,
        secureRandom: SecureRandom = SECURE_RANDOM,
    ): OutputStream {
        require(passphrase.isNotEmpty()) { "Passphrase must not be empty" }
        require(scryptLogN in MIN_SCRYPT_LOG_N..MAX_SCRYPT_LOG_N) {
            "scrypt work factor log2(N) must be between $MIN_SCRYPT_LOG_N and $MAX_SCRYPT_LOG_N (got $scryptLogN)"
        }
        return AgeScryptOutputStream(sink, passphrase, scryptLogN, secureRandom)
    }

    /**
     * Encrypts [plaintext] using standard `age-encryption.org/v1` `scrypt` format.
     */
    fun encryptScrypt(
        plaintext: ByteArray,
        passphrase: String,
        scryptLogN: Int = DEFAULT_SCRYPT_LOG_N,
        secureRandom: SecureRandom = SECURE_RANDOM,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        newScryptEncryptingStream(output, passphrase, scryptLogN, secureRandom).use { ageOut ->
            ageOut.write(plaintext)
        }
        return output.toByteArray()
    }

    /**
     * Decrypts a standard `age-encryption.org/v1` `scrypt`-encrypted archive using [passphrase].
     * Throws [GeneralSecurityException] if the passphrase is wrong or if any header/payload
     * integrity check fails, or [IllegalArgumentException] if the file structure is malformed.
     */
    fun decryptScrypt(
        ageBytes: ByteArray,
        passphrase: String,
        maxScryptLogN: Int = MAX_SCRYPT_LOG_N,
    ): ByteArray {
        require(passphrase.isNotEmpty()) { "Passphrase must not be empty" }

        val parsedHeader = parseHeader(ageBytes, maxScryptLogN)
        val passphraseBytes = passphrase.toByteArray(Charsets.UTF_8)
        val wrapKey = ByteArray(AEAD_KEY_BYTES)
        var fileKey: ByteArray? = null
        var headerKey: ByteArray? = null
        var payloadKey: ByteArray? = null

        try {
            deriveScryptWrapKey(passphraseBytes, parsedHeader.salt, parsedHeader.scryptLogN).copyInto(wrapKey)

            fileKey =
                try {
                    aeadDecrypt(
                        key = wrapKey,
                        nonce = ByteArray(AEAD_NONCE_BYTES),
                        ciphertextWithTag = parsedHeader.wrappedFileKey,
                    )
                } catch (e: InvalidCipherTextException) {
                    throw GeneralSecurityException("Incorrect passphrase or corrupted age scrypt stanza", e)
                }
            if (fileKey.size != FILE_KEY_BYTES) {
                throw GeneralSecurityException("Invalid unwrapped age file key length: ${fileKey.size}")
            }

            headerKey = hkdfSha256(ikm = fileKey, salt = null, info = HKDF_HEADER_INFO)
            val expectedMac = hmacSha256(headerKey, parsedHeader.macSignedBytes)
            if (!MessageDigest.isEqual(expectedMac, parsedHeader.headerMac)) {
                throw GeneralSecurityException("Invalid age header MAC")
            }

            val payloadStart = parsedHeader.payloadOffset
            val remainingPayloadBytes = ageBytes.size - payloadStart
            if (remainingPayloadBytes < PAYLOAD_NONCE_BYTES + AEAD_TAG_BYTES) {
                throw GeneralSecurityException("Truncated age STREAM payload")
            }

            val payloadNonce = ageBytes.copyOfRange(payloadStart, payloadStart + PAYLOAD_NONCE_BYTES)
            payloadKey = hkdfSha256(ikm = fileKey, salt = payloadNonce, info = HKDF_PAYLOAD_INFO)

            val encryptedChunkMax = STREAM_CHUNK_SIZE + AEAD_TAG_BYTES
            val plaintextOut = ByteArrayOutputStream()
            var offset = payloadStart + PAYLOAD_NONCE_BYTES
            var chunkCounter = 0L
            var sawFinalChunk = false

            while (offset < ageBytes.size) {
                val bytesLeft = ageBytes.size - offset
                if (bytesLeft < AEAD_TAG_BYTES) {
                    throw GeneralSecurityException("Truncated age STREAM chunk at counter $chunkCounter")
                }
                val isLastSlice = bytesLeft <= encryptedChunkMax
                val chunkCipherLen = if (isLastSlice) bytesLeft else encryptedChunkMax
                val chunkSlice = ageBytes.copyOfRange(offset, offset + chunkCipherLen)

                val nonce = buildStreamNonce(chunkCounter, isFinal = isLastSlice)
                val chunkPlain =
                    try {
                        aeadDecrypt(key = payloadKey, nonce = nonce, ciphertextWithTag = chunkSlice)
                    } catch (e: InvalidCipherTextException) {
                        if (isLastSlice) {
                            // Could be a truncated non-final chunk whose final chunk was cut off; either way invalid
                            throw GeneralSecurityException("Failed to authenticate age STREAM chunk $chunkCounter", e)
                        }
                        throw GeneralSecurityException("Failed to authenticate age STREAM chunk $chunkCounter", e)
                    }

                if (isLastSlice && chunkCounter > 0L && chunkPlain.isEmpty()) {
                    throw GeneralSecurityException("Empty final chunk is forbidden in multi-chunk age STREAM")
                }

                plaintextOut.write(chunkPlain)
                offset += chunkCipherLen
                chunkCounter += 1L
                if (isLastSlice) {
                    sawFinalChunk = true
                }
            }

            if (!sawFinalChunk) {
                throw GeneralSecurityException("Missing final chunk in age STREAM payload")
            }

            return plaintextOut.toByteArray()
        } finally {
            passphraseBytes.fill(0)
            wrapKey.fill(0)
            fileKey?.fill(0)
            headerKey?.fill(0)
            payloadKey?.fill(0)
        }
    }

    private class AgeScryptOutputStream(
        private val sink: OutputStream,
        passphrase: String,
        scryptLogN: Int,
        secureRandom: SecureRandom,
    ) : OutputStream() {
        private val payloadKey: ByteArray
        private val chunkBuffer = ByteArray(STREAM_CHUNK_SIZE)
        private var bufferedBytes = 0
        private var chunkCounter = 0L
        private var closed = false

        init {
            val passphraseBytes = passphrase.toByteArray(Charsets.UTF_8)
            val fileKey = ByteArray(FILE_KEY_BYTES)
            val scryptSalt = ByteArray(SCRYPT_SALT_BYTES)
            val payloadNonce = ByteArray(PAYLOAD_NONCE_BYTES)
            var wrapKey: ByteArray? = null
            var headerKey: ByteArray? = null

            try {
                secureRandom.nextBytes(fileKey)
                secureRandom.nextBytes(scryptSalt)
                secureRandom.nextBytes(payloadNonce)

                wrapKey = deriveScryptWrapKey(passphraseBytes, scryptSalt, scryptLogN)
                val wrappedFileKey =
                    aeadEncrypt(
                        key = wrapKey,
                        nonce = ByteArray(AEAD_NONCE_BYTES),
                        plaintext = fileKey,
                        plaintextOffset = 0,
                        plaintextLen = fileKey.size,
                    )

                val saltB64 = encodeUnpaddedBase64(scryptSalt)
                val wrappedKeyB64 = encodeUnpaddedBase64(wrappedFileKey)
                val headerPrefix =
                    buildString {
                        append(HEADER_VERSION_LINE).append('\n')
                        append("-> scrypt ")
                            .append(saltB64)
                            .append(' ')
                            .append(scryptLogN)
                            .append('\n')
                        append(wrappedKeyB64).append('\n')
                        append("---")
                    }
                val headerPrefixBytes = headerPrefix.toByteArray(Charsets.US_ASCII)

                headerKey = hkdfSha256(ikm = fileKey, salt = null, info = HKDF_HEADER_INFO)
                val headerMac = hmacSha256(headerKey, headerPrefixBytes)
                val headerMacLineSuffix = " ${encodeUnpaddedBase64(headerMac)}\n".toByteArray(Charsets.US_ASCII)

                payloadKey = hkdfSha256(ikm = fileKey, salt = payloadNonce, info = HKDF_PAYLOAD_INFO)

                sink.write(headerPrefixBytes)
                sink.write(headerMacLineSuffix)
                sink.write(payloadNonce)
            } finally {
                passphraseBytes.fill(0)
                fileKey.fill(0)
                wrapKey?.fill(0)
                headerKey?.fill(0)
            }
        }

        override fun write(b: Int) {
            ensureOpen()
            if (bufferedBytes == STREAM_CHUNK_SIZE) {
                flushChunk(isFinal = false)
            }
            chunkBuffer[bufferedBytes++] = b.toByte()
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            ensureOpen()
            if (off < 0 || len < 0 || off + len > b.size) {
                throw IndexOutOfBoundsException("off=$off, len=$len, size=${b.size}")
            }
            if (len == 0) {
                return
            }

            var cursor = off
            var remaining = len
            while (remaining > 0) {
                // Only flush a full 64 KiB chunk as non-final once we know at least 1 additional byte follows.
                if (bufferedBytes == STREAM_CHUNK_SIZE) {
                    flushChunk(isFinal = false)
                }
                val toCopy = minOf(remaining, STREAM_CHUNK_SIZE - bufferedBytes)
                System.arraycopy(b, cursor, chunkBuffer, bufferedBytes, toCopy)
                bufferedBytes += toCopy
                cursor += toCopy
                remaining -= toCopy
            }
        }

        override fun flush() {
            ensureOpen()
            sink.flush()
        }

        override fun close() {
            if (closed) {
                return
            }
            closed = true
            try {
                flushChunk(isFinal = true)
                sink.flush()
            } finally {
                chunkBuffer.fill(0)
                payloadKey.fill(0)
                sink.close()
            }
        }

        private fun flushChunk(isFinal: Boolean) {
            val nonce = buildStreamNonce(chunkCounter, isFinal = isFinal)
            val encryptedChunk =
                aeadEncrypt(
                    key = payloadKey,
                    nonce = nonce,
                    plaintext = chunkBuffer,
                    plaintextOffset = 0,
                    plaintextLen = bufferedBytes,
                )
            sink.write(encryptedChunk)
            bufferedBytes = 0
            chunkCounter += 1L
        }

        private fun ensureOpen() {
            check(!closed) { "AgeScryptOutputStream is already closed" }
        }
    }

    private class ParsedScryptHeader(
        val salt: ByteArray,
        val scryptLogN: Int,
        val wrappedFileKey: ByteArray,
        val macSignedBytes: ByteArray,
        val headerMac: ByteArray,
        val payloadOffset: Int,
    )

    private fun parseHeader(
        ageBytes: ByteArray,
        maxScryptLogN: Int,
    ): ParsedScryptHeader {
        var cursor = 0

        fun readAsciiLine(): Pair<String, Int> {
            val lineStart = cursor
            while (cursor < ageBytes.size && ageBytes[cursor] != '\n'.code.toByte()) {
                val byteVal = ageBytes[cursor].toInt() and 0xFF
                require(byteVal in 0x20..0x7E) { "Invalid non-printable ASCII byte in age header: 0x${byteVal.toString(16)}" }
                cursor++
            }
            require(cursor < ageBytes.size && ageBytes[cursor] == '\n'.code.toByte()) {
                "Unexpected EOF while reading age header"
            }
            val line = String(ageBytes, lineStart, cursor - lineStart, Charsets.US_ASCII)
            cursor++ // consume '\n'
            return line to lineStart
        }

        val (versionLine, _) = readAsciiLine()
        require(versionLine == HEADER_VERSION_LINE) { "Unsupported age version line: $versionLine" }

        val (stanzaHeader, _) = readAsciiLine()
        val stanzaParts = stanzaHeader.split(' ')
        require(stanzaParts.size == 4 && stanzaParts[0] == "->" && stanzaParts[1] == "scrypt") {
            "Expected single scrypt recipient stanza, got: $stanzaHeader"
        }

        val salt = decodeCanonicalUnpaddedBase64(stanzaParts[2])
        require(salt.size == SCRYPT_SALT_BYTES) { "Invalid age scrypt salt size: ${salt.size}" }

        val logNToken = stanzaParts[3]
        require(logNToken.matches(Regex("^[1-9][0-9]*$"))) { "Invalid age scrypt work factor: $logNToken" }
        val logN = logNToken.toIntOrNull() ?: throw IllegalArgumentException("Work factor out of range: $logNToken")
        require(logN in 1..maxScryptLogN) { "Unsupported age scrypt work factor log2(N)=$logN (max=$maxScryptLogN)" }

        val bodyBuilder = StringBuilder()
        while (true) {
            val (line, lineStart) = readAsciiLine()
            if (line.startsWith("---")) {
                require(line.startsWith("--- ")) { "Malformed age header MAC line" }
                val macToken = line.substring(4)
                val headerMac = decodeCanonicalUnpaddedBase64(macToken)
                require(headerMac.size == AEAD_KEY_BYTES) { "Invalid age header MAC length: ${headerMac.size}" }

                val wrappedFileKey = decodeCanonicalUnpaddedBase64(bodyBuilder.toString())
                require(wrappedFileKey.size == FILE_KEY_BYTES + AEAD_TAG_BYTES) {
                    "Invalid wrapped age file key size: ${wrappedFileKey.size}"
                }

                // MAC covers everything from start of header up to and including "---"
                val macSignedBytes = ageBytes.copyOfRange(0, lineStart + 3)
                return ParsedScryptHeader(
                    salt = salt,
                    scryptLogN = logN,
                    wrappedFileKey = wrappedFileKey,
                    macSignedBytes = macSignedBytes,
                    headerMac = headerMac,
                    payloadOffset = cursor,
                )
            }
            require(line.length <= 64) { "Age stanza body line exceeds 64 columns" }
            bodyBuilder.append(line)
            if (line.length < 64) {
                // Final line of stanza body; next line must be "--- <mac>"
                val (macLine, macLineStart) = readAsciiLine()
                require(macLine.startsWith("--- ")) {
                    "Expected age header MAC line after scrypt stanza, got: $macLine"
                }
                val macToken = macLine.substring(4)
                val headerMac = decodeCanonicalUnpaddedBase64(macToken)
                require(headerMac.size == AEAD_KEY_BYTES) { "Invalid age header MAC length: ${headerMac.size}" }

                val wrappedFileKey = decodeCanonicalUnpaddedBase64(bodyBuilder.toString())
                require(wrappedFileKey.size == FILE_KEY_BYTES + AEAD_TAG_BYTES) {
                    "Invalid wrapped age file key size: ${wrappedFileKey.size}"
                }

                val macSignedBytes = ageBytes.copyOfRange(0, macLineStart + 3)
                return ParsedScryptHeader(
                    salt = salt,
                    scryptLogN = logN,
                    wrappedFileKey = wrappedFileKey,
                    macSignedBytes = macSignedBytes,
                    headerMac = headerMac,
                    payloadOffset = cursor,
                )
            }
        }
    }

    private fun deriveScryptWrapKey(
        passphraseBytes: ByteArray,
        salt: ByteArray,
        scryptLogN: Int,
    ): ByteArray {
        val labeledSalt = ByteArray(SCRYPT_SALT_LABEL.size + salt.size)
        System.arraycopy(SCRYPT_SALT_LABEL, 0, labeledSalt, 0, SCRYPT_SALT_LABEL.size)
        System.arraycopy(salt, 0, labeledSalt, SCRYPT_SALT_LABEL.size, salt.size)
        return synchronized(SCRYPT_DERIVATION_LOCK) {
            SCrypt.generate(passphraseBytes, labeledSalt, 1 shl scryptLogN, SCRYPT_R, SCRYPT_P, AEAD_KEY_BYTES)
        }
    }

    private fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray?,
        info: ByteArray,
    ): ByteArray {
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(ikm, salt?.takeIf { it.isNotEmpty() }, info))
        val okm = ByteArray(AEAD_KEY_BYTES)
        hkdf.generateBytes(okm, 0, AEAD_KEY_BYTES)
        return okm
    }

    private fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val hmac = HMac(SHA256Digest())
        hmac.init(KeyParameter(key))
        hmac.update(data, 0, data.size)
        val out = ByteArray(AEAD_KEY_BYTES)
        hmac.doFinal(out, 0)
        return out
    }

    private fun aeadEncrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        plaintextOffset: Int,
        plaintextLen: Int,
    ): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key), AEAD_TAG_BITS, nonce, null))
        val output = ByteArray(cipher.getOutputSize(plaintextLen))
        var written =
            if (plaintextLen > 0) {
                cipher.processBytes(plaintext, plaintextOffset, plaintextLen, output, 0)
            } else {
                0
            }
        written += cipher.doFinal(output, written)
        check(written == output.size) { "Unexpected ChaCha20-Poly1305 output length: $written != ${output.size}" }
        return output
    }

    private fun aeadDecrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextWithTag: ByteArray,
    ): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(key), AEAD_TAG_BITS, nonce, null))
        val output = ByteArray(cipher.getOutputSize(ciphertextWithTag.size))
        var written = cipher.processBytes(ciphertextWithTag, 0, ciphertextWithTag.size, output, 0)
        written += cipher.doFinal(output, written)
        return if (written == output.size) output else output.copyOf(written)
    }

    private fun buildStreamNonce(
        chunkCounter: Long,
        isFinal: Boolean,
    ): ByteArray {
        require(chunkCounter >= 0L) { "Negative STREAM chunk counter" }
        val nonce = ByteArray(AEAD_NONCE_BYTES)
        // Bytes 0..10: big-endian 88-bit chunk counter (fits 64-bit positive Long in bytes 3..10)
        var c = chunkCounter
        for (idx in 10 downTo 3) {
            nonce[idx] = (c and 0xFFL).toByte()
            c = c ushr 8
        }
        nonce[11] = if (isFinal) 0x01 else 0x00
        return nonce
    }

    private fun encodeUnpaddedBase64(bytes: ByteArray): String = UNPADDED_BASE64_ENCODER.encodeToString(bytes)

    internal fun decodeCanonicalUnpaddedBase64(encoded: String): ByteArray {
        require(!encoded.contains('=')) { "Padding '=' is not allowed in age Base64" }
        require(encoded.length % 4 != 1) { "Invalid age Base64 length: ${encoded.length}" }
        for (ch in encoded) {
            require(base64Sextet(ch) >= 0) { "Invalid Base64 character: '$ch'" }
        }
        val rem = encoded.length % 4
        if (rem == 2) {
            val lastVal = base64Sextet(encoded.last())
            require((lastVal and 0x0F) == 0) { "Non-canonical trailing bits in Base64 token" }
        } else if (rem == 3) {
            val lastVal = base64Sextet(encoded.last())
            require((lastVal and 0x03) == 0) { "Non-canonical trailing bits in Base64 token" }
        }
        return Base64.getDecoder().decode(encoded)
    }

    private fun base64Sextet(ch: Char): Int =
        when (ch) {
            in 'A'..'Z' -> ch - 'A'
            in 'a'..'z' -> ch - 'a' + 26
            in '0'..'9' -> ch - '0' + 52
            '+' -> 62
            '/' -> 63
            else -> -1
        }
}
