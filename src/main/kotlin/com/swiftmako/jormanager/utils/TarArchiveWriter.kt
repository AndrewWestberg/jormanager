package com.swiftmako.jormanager.utils

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream

/**
 * Minimal, dependency-free POSIX.1-1988 `ustar` `.tar` writer with POSIX.1-2001 PAX (`typeflag = 'x'`)
 * extended header support for long (>100-byte) or non-ASCII UTF-8 entry paths, plus deterministic
 * duplicate filename disambiguation for key backups.
 */
class TarArchiveWriter(
    private val out: OutputStream,
    private val defaultMtimeEpochSeconds: Long = 0L,
) : Closeable {
    private var closed = false

    fun writeEntry(
        name: String,
        content: ByteArray,
        mode: Int = DEFAULT_KEY_FILE_MODE,
        mtimeEpochSeconds: Long = defaultMtimeEpochSeconds,
    ) {
        check(!closed) { "TarArchiveWriter is already closed" }
        val cleanName = sanitizeTarEntryName(name)
        require(content.size.toLong() <= MAX_OCTAL_SIZE) { "Tar entry '$cleanName' exceeds 8 GiB octal size limit" }

        val utf8NameBytes = cleanName.toByteArray(Charsets.UTF_8)
        val isPurePrintableAscii = utf8NameBytes.all { (it.toInt() and 0xFF) in 0x20..0x7E }

        if (utf8NameBytes.size > USTAR_NAME_FIELD_BYTES || !isPurePrintableAscii) {
            val paxRecord = buildPaxRecord("path", cleanName)
            val fallbackHeaderName =
                cleanName
                    .filter { it.code in 0x20..0x7E }
                    .ifEmpty { "entry" }
                    .take(80)
            writeUstarHeader(
                nameBytes = "PaxHeaders.0/$fallbackHeaderName".take(USTAR_NAME_FIELD_BYTES).toByteArray(Charsets.US_ASCII),
                mode = 0b110_100_100, // 0644 for metadata header
                size = paxRecord.size.toLong(),
                mtimeEpochSeconds = mtimeEpochSeconds,
                typeFlag = TYPEFLAG_PAX_EXTENDED,
            )
            out.write(paxRecord)
            writeBlockPadding(paxRecord.size)

            val truncatedAsciiName =
                fallbackHeaderName
                    .take(USTAR_NAME_FIELD_BYTES)
                    .toByteArray(Charsets.US_ASCII)
            writeUstarHeader(
                nameBytes = truncatedAsciiName,
                mode = mode,
                size = content.size.toLong(),
                mtimeEpochSeconds = mtimeEpochSeconds,
                typeFlag = TYPEFLAG_REGULAR_FILE,
            )
        } else {
            writeUstarHeader(
                nameBytes = utf8NameBytes,
                mode = mode,
                size = content.size.toLong(),
                mtimeEpochSeconds = mtimeEpochSeconds,
                typeFlag = TYPEFLAG_REGULAR_FILE,
            )
        }

        if (content.isNotEmpty()) {
            out.write(content)
            writeBlockPadding(content.size)
        }
    }

    override fun close() {
        if (closed) {
            return
        }
        closed = true
        try {
            // Standard tar EOF marker: two 512-byte zero blocks (1024 zero bytes)
            out.write(ByteArray(TAR_BLOCK_BYTES * 2))
            out.flush()
        } finally {
            out.close()
        }
    }

    private fun writeUstarHeader(
        nameBytes: ByteArray,
        mode: Int,
        size: Long,
        mtimeEpochSeconds: Long,
        typeFlag: Byte,
    ) {
        val header = ByteArray(TAR_BLOCK_BYTES)

        // 0..99: name (100 bytes)
        System.arraycopy(nameBytes, 0, header, 0, minOf(nameBytes.size, USTAR_NAME_FIELD_BYTES))
        // 100..107: mode (8 bytes, 7 octal digits + NUL)
        writeOctalField(header, offset = 100, length = 8, value = mode.toLong())
        // 108..115: uid (8 bytes)
        writeOctalField(header, offset = 108, length = 8, value = 0L)
        // 116..123: gid (8 bytes)
        writeOctalField(header, offset = 116, length = 8, value = 0L)
        // 124..135: size (12 bytes, 11 octal digits + NUL)
        writeOctalField(header, offset = 124, length = 12, value = size)
        // 136..147: mtime (12 bytes, 11 octal digits + NUL)
        writeOctalField(header, offset = 136, length = 12, value = mtimeEpochSeconds.coerceAtLeast(0L))
        // 148..155: chksum placeholder (8 ASCII spaces while computing checksum)
        for (i in 148 until 156) {
            header[i] = ' '.code.toByte()
        }
        // 156: typeflag
        header[156] = typeFlag
        // 257..262: magic ("ustar\u0000")
        System.arraycopy(USTAR_MAGIC, 0, header, 257, USTAR_MAGIC.size)
        // 263..264: version ("00")
        header[263] = '0'.code.toByte()
        header[264] = '0'.code.toByte()

        var checksum = 0L
        for (b in header) {
            checksum += (b.toInt() and 0xFF).toLong()
        }
        // Standard checksum format: 6 octal digits + NUL + space
        val checksumOctal = checksum.toString(8).padStart(6, '0')
        val checksumBytes = checksumOctal.toByteArray(Charsets.US_ASCII)
        System.arraycopy(checksumBytes, 0, header, 148, 6)
        header[154] = 0
        header[155] = ' '.code.toByte()

        out.write(header)
    }

    private fun writeOctalField(
        buffer: ByteArray,
        offset: Int,
        length: Int,
        value: Long,
    ) {
        val digits = length - 1
        val octal = value.toString(8).padStart(digits, '0')
        require(octal.length == digits) { "Octal value $value overflows field of $digits digits" }
        val ascii = octal.toByteArray(Charsets.US_ASCII)
        System.arraycopy(ascii, 0, buffer, offset, digits)
        buffer[offset + digits] = 0
    }

    private fun writeBlockPadding(contentLength: Int) {
        val remainder = contentLength % TAR_BLOCK_BYTES
        if (remainder != 0) {
            out.write(ByteArray(TAR_BLOCK_BYTES - remainder))
        }
    }

    data class TarEntryData(
        val name: String,
        val mode: Int,
        val content: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TarEntryData) return false
            return name == other.name && mode == other.mode && content.contentEquals(other.content)
        }

        override fun hashCode(): Int {
            var result = name.hashCode()
            result = 31 * result + mode
            result = 31 * result + content.contentHashCode()
            return result
        }
    }

    companion object {
        const val DEFAULT_KEY_FILE_MODE: Int = 384 // 0600 octal (-rw-------)
        private const val TAR_BLOCK_BYTES = 512
        private const val USTAR_NAME_FIELD_BYTES = 100
        private const val MAX_OCTAL_SIZE = 0x1_FFFF_FFFFL // 8 GiB - 1 (077777777777 octal)
        private const val TYPEFLAG_REGULAR_FILE: Byte = '0'.code.toByte()
        private const val TYPEFLAG_PAX_EXTENDED: Byte = 'x'.code.toByte()
        private val USTAR_MAGIC = byteArrayOf('u'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte(), 'r'.code.toByte(), 0)

        /**
         * Sanitizes a raw filename into a safe relative tar entry path (preventing absolute paths,
         * `..` traversal segments, NUL bytes, or empty names).
         */
        fun sanitizeTarEntryName(rawName: String): String {
            val withoutNul = rawName.replace("\u0000", "").replace('\\', '/')
            val safeSegments = ArrayDeque<String>()
            for (rawSegment in withoutNul.split('/')) {
                val segment = rawSegment.trim()
                when {
                    segment.isEmpty() || segment == "." -> Unit
                    segment == ".." ->
                        if (safeSegments.isNotEmpty()) {
                            safeSegments.removeLast()
                        }
                    else -> safeSegments.addLast(segment)
                }
            }
            return if (safeSegments.isEmpty()) "unnamed" else safeSegments.joinToString("/")
        }

        /**
         * Disambiguates duplicate tar entry names deterministically so no entry ever overwrites
         * another entry or collides with a pre-existing name in [rawNames].
         *
         * Example:
         * `["pool.itn.skey", "pool.itn.skey", "pool.itn-2.skey"]` ->
         * `["pool.itn.skey", "pool.itn-3.skey", "pool.itn-2.skey"]`.
         */
        fun disambiguateEntryNames(rawNames: List<String>): List<String> {
            val sanitized = rawNames.map(::sanitizeTarEntryName)
            // Track how many unclaimed occurrences of each sanitized original name remain later in the list
            // so a generated `-2` suffix never steals a later file's true original name.
            val remainingOriginalCounts = mutableMapOf<String, Int>()
            for (name in sanitized) {
                remainingOriginalCounts[name] = (remainingOriginalCounts[name] ?: 0) + 1
            }

            val usedNames = HashSet<String>(sanitized.size)
            val nextSuffixByBase = mutableMapOf<String, Int>()
            val result = ArrayList<String>(sanitized.size)

            for (name in sanitized) {
                val leftAfterThis = (remainingOriginalCounts[name] ?: 1) - 1
                if (leftAfterThis <= 0) {
                    remainingOriginalCounts.remove(name)
                } else {
                    remainingOriginalCounts[name] = leftAfterThis
                }

                if (usedNames.add(name)) {
                    result.add(name)
                    continue
                }

                var counter = nextSuffixByBase[name] ?: 2
                while (true) {
                    val candidate = insertDisambiguationSuffix(name, counter)
                    counter++
                    if (candidate !in usedNames && candidate !in remainingOriginalCounts) {
                        usedNames.add(candidate)
                        nextSuffixByBase[name] = counter
                        result.add(candidate)
                        break
                    }
                }
            }

            return result
        }

        internal fun insertDisambiguationSuffix(
            name: String,
            number: Int,
        ): String {
            val lastSlash = name.lastIndexOf('/')
            val lastDot = name.lastIndexOf('.')
            return if (lastDot > lastSlash + 1) {
                "${name.substring(0, lastDot)}-$number${name.substring(lastDot)}"
            } else {
                "$name-$number"
            }
        }

        internal fun buildPaxRecord(
            key: String,
            value: String,
        ): ByteArray {
            val suffix = " $key=$value\n"
            val suffixBytesLen = suffix.toByteArray(Charsets.UTF_8).size
            var totalLen = suffixBytesLen + suffixBytesLen.toString().length
            while (true) {
                val candidateLen = suffixBytesLen + totalLen.toString().length
                if (candidateLen == totalLen) {
                    return "$totalLen$suffix".toByteArray(Charsets.UTF_8)
                }
                totalLen = candidateLen
            }
        }

        /**
         * Reads entries from a USTAR/PAX `.tar` byte array (used for round-trip verification).
         */
        fun readTarEntries(tarBytes: ByteArray): List<TarEntryData> {
            require(tarBytes.size % TAR_BLOCK_BYTES == 0) {
                "Tar archive size (${tarBytes.size}) is not a multiple of $TAR_BLOCK_BYTES"
            }
            val entries = mutableListOf<TarEntryData>()
            var offset = 0
            var pendingPaxPath: String? = null

            while (offset + TAR_BLOCK_BYTES <= tarBytes.size) {
                val header = tarBytes.copyOfRange(offset, offset + TAR_BLOCK_BYTES)
                offset += TAR_BLOCK_BYTES

                if (header.all { it == 0.toByte() }) {
                    break
                }

                val storedChecksum = parseOctalField(header, 148, 8).toInt()
                val headerForSum = header.copyOf()
                for (i in 148 until 156) {
                    headerForSum[i] = ' '.code.toByte()
                }
                val computedChecksum = headerForSum.sumOf { it.toInt() and 0xFF }
                require(storedChecksum == computedChecksum) {
                    "Tar header checksum mismatch: stored=$storedChecksum, computed=$computedChecksum"
                }

                val name = readNullTerminatedString(header, 0, USTAR_NAME_FIELD_BYTES)
                val prefix = readNullTerminatedString(header, 345, 155)
                val fullUstarName = if (prefix.isNotEmpty()) "$prefix/$name" else name
                val mode = parseOctalField(header, 100, 8).toInt()
                val size = parseOctalField(header, 124, 12)
                require(size in 0..Int.MAX_VALUE) { "Invalid tar entry size: $size" }
                val typeFlag = header[156]

                val contentEnd = offset + size.toInt()
                require(contentEnd <= tarBytes.size) { "Truncated tar entry '$fullUstarName'" }
                val content = tarBytes.copyOfRange(offset, contentEnd)

                val paddedBlocks = ((size + TAR_BLOCK_BYTES - 1) / TAR_BLOCK_BYTES).toInt()
                offset += paddedBlocks * TAR_BLOCK_BYTES

                if (typeFlag == TYPEFLAG_PAX_EXTENDED) {
                    pendingPaxPath = parsePaxPath(content)
                } else if (typeFlag == TYPEFLAG_REGULAR_FILE || typeFlag == 0.toByte()) {
                    val effectiveName = pendingPaxPath ?: fullUstarName
                    pendingPaxPath = null
                    entries.add(TarEntryData(name = effectiveName, mode = mode, content = content))
                } else {
                    pendingPaxPath = null
                }
            }

            return entries
        }

        private fun readNullTerminatedString(
            bytes: ByteArray,
            offset: Int,
            maxLen: Int,
        ): String {
            var len = 0
            while (len < maxLen && bytes[offset + len] != 0.toByte()) {
                len++
            }
            return String(bytes, offset, len, Charsets.UTF_8)
        }

        private fun parseOctalField(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ): Long {
            val raw =
                String(bytes, offset, length, Charsets.US_ASCII)
                    .trim { it == '\u0000' || it == ' ' }
            return if (raw.isEmpty()) 0L else raw.toLong(8)
        }

        private fun parsePaxPath(paxBytes: ByteArray): String? {
            val out = ByteArrayOutputStream()
            var cursor = 0
            var path: String? = null
            while (cursor < paxBytes.size) {
                val spaceIdx = (cursor until paxBytes.size).firstOrNull { paxBytes[it] == ' '.code.toByte() } ?: break
                val recordLen = String(paxBytes, cursor, spaceIdx - cursor, Charsets.US_ASCII).toInt()
                val recordEnd = cursor + recordLen
                // Strip trailing '\n'
                val kvLen = (recordEnd - (spaceIdx + 1) - 1).coerceAtLeast(0)
                out.reset()
                out.write(paxBytes, spaceIdx + 1, kvLen)
                val kv = out.toString(Charsets.UTF_8)
                if (kv.startsWith("path=")) {
                    path = kv.removePrefix("path=")
                }
                cursor = recordEnd
            }
            return path
        }
    }
}
