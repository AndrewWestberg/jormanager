package com.swiftmako.jormanager.nodeclient.protocols.blockfetch

import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.*
import com.swiftmako.jormanager.utils.Blake2b
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.hash256
import com.swiftmako.jormanager.utils.isUntaggedNull
import com.swiftmako.jormanager.utils.rawBytes
import com.swiftmako.jormanager.utils.requireOutermostTag
import com.swiftmako.jormanager.utils.requireUntaggedArray
import com.swiftmako.jormanager.utils.requireUntaggedBoolean
import com.swiftmako.jormanager.utils.requireUntaggedBytes
import com.swiftmako.jormanager.utils.requireUntaggedEntries
import com.swiftmako.jormanager.utils.requireUntaggedInteger
import com.swiftmako.jormanager.utils.requireUntaggedTextBytes
import com.swiftmako.jormanager.utils.requireUntaggedUnsigned
import java.math.BigInteger
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString

/** Dijkstra only. Dispatch older eras to their own decoder. */
object DijkstraBlockDecoder {
    private val commonKeys = setOf(0, 1, 3, 4, 5, 7, 8, 9, 11, 14, 15, 18, 19, 20, 21, 22, 24, 25, 26)
    private val topKeys = commonKeys + setOf(2, 13, 16, 17, 23, 27)
    private val nonStrictConwayWitnessKeys = setOf(0, 1, 2, 4)
    private val maxWord64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)
    private val minInt64 = BigInteger.ONE.shiftLeft(63).negate()
    private val maxInt64 = BigInteger.ONE.shiftLeft(63).subtract(BigInteger.ONE)

    fun isValidBlsPublicKeySize(size: Int): Boolean = size == 96 || size == 192

    fun isValidBlsKeyAndProof(
        publicKey: ByteArray,
        proof: ByteArray,
    ): Boolean = (publicKey.size == 192 && proof.size == 96) || (publicKey.size == 96 && proof.size == 48)

    fun decodeBlock(bytes: ByteArray): DecodedLedgerBlock {
        val root = JormanagerCbor.decodeLedger(bytes).requireUntaggedArray().also {
            require(it.size == 2) { "Dijkstra block must have two elements" }
        }
        val header = root[0]
        val details = header(header)
        val body = root[1].requireUntaggedArray().also { require(it.size == 3) { "Invalid Dijkstra block body" } }
        val leios = nullable(body[1])
        leios?.let {
            val cert = it.requireUntaggedArray()
            require(cert.size == 2 && byteString(cert[0]).size <= 8192 && byteString(cert[1]).size == 48) { "Invalid Leios certificate" }
        }
        val peras = nullable(body[2])
        peras?.let(::byteString)
        require(details.containsLeiosCertificate == (leios != null)) { "Header certificate flag does not match body" }
        return DecodedLedgerBlock(header, root[1], body[0].requireUntaggedArray().map { batch(it, true) }, leios, peras, details, encoded = bytes)
    }

    private fun header(item: CborDataItem): DecodedDijkstraHeader {
        val outer = item.requireUntaggedArray()
        require(outer.size == 2) { "Invalid Dijkstra header" }
        val h = outer[0].requireUntaggedArray()
        require(h.size == 12) { "Invalid Dijkstra header body" }

        fun fixed(
            s: CborDataItem,
            size: Int
        ): ByteArray = byteString(s).also { require(it.size == size) { "Invalid header field length" } }
        val block = coin(h[0])
        val slot = coin(h[1])
        val previous = nullable(h[2])?.let { fixed(it, 32) }
        val issuer = fixed(h[3], 32)
        val vrfKey = fixed(h[4], 32)
        val vrf = h[5].requireUntaggedArray()
        require(vrf.size == 2)
        val vrfResult = fixed(vrf[0], 64)
        val vrfProof = fixed(vrf[1], 80)
        val size = unsigned(h[6])
        require(size.bitLength() <= 32)
        val bodyHash = fixed(h[7], 32)
        val ocert = h[8].requireUntaggedArray()
        require(ocert.size == 4)
        fixed(ocert[0], 32)
        coin(ocert[1])
        coin(ocert[2])
        fixed(ocert[3], 64)
        val version = h[9].requireUntaggedArray()
        require(version.size == 2)
        val major = unsigned(version[0])
        val software = unsigned(version[1])
        require(major.bitLength() <= 32 && software.bitLength() <= 32)
        val contains = h[10].requireUntaggedBoolean()
        val announcement = nullable(h[11])?.let {
            val a = it.requireUntaggedArray()
            require(a.size == 2)
            val n = unsigned(a[1])
            require(n.bitLength() <= 32)
            DecodedEbAnnouncement(fixed(a[0], 32), n)
        }
        val signature = fixed(outer[1], 448)
        val headerHash = Blake2b.hash256(outer[0].rawBytes(), signature)
        return DecodedDijkstraHeader(
            outer[0],
            block,
            slot,
            previous,
            size,
            bodyHash,
            major,
            software,
            contains,
            announcement,
            issuer,
            vrfKey,
            vrfResult,
            vrfProof,
            headerHash,
        )
    }

    fun decodeHeader(bytes: ByteArray): DecodedDijkstraHeader = header(JormanagerCbor.decodeLedger(bytes))

    fun decodeSubmittedTransaction(bytes: ByteArray): DecodedTransactionBatch = batch(JormanagerCbor.decodeLedger(bytes), false)

    fun decodeIncludedTransaction(bytes: ByteArray): DecodedTransactionBatch = batch(JormanagerCbor.decodeLedger(bytes), true)

    fun decodeChildTransaction(bytes: ByteArray): DecodedTransactionMember {
        val parts = JormanagerCbor.decodeLedger(bytes).requireUntaggedArray()
        require(parts.size == 3) { "Child transaction must have three elements" }
        return member(parts[0], parts[1], parts[2], false)
    }

    private fun batch(
        raw: CborDataItem,
        included: Boolean
    ): DecodedTransactionBatch {
        val parts = raw.requireUntaggedArray()
        val valid: Boolean?
        val auxiliary: CborDataItem
        if (included) {
            require(parts.size == 4) { "Block transaction must have four elements" }
            auxiliary = parts[2]
            valid = parts[3].requireUntaggedBoolean()
        } else {
            require(parts.size == 3 || parts.size == 4) { "Submitted transaction must have three or four elements" }
            if (parts.size == 4) require(parts[2].requireUntaggedBoolean()) { "Submitted legacy validity flag must be true" }
            auxiliary = parts.last()
            valid = null
        }
        val parent = member(parts[0], parts[1], auxiliary, true)
        val children = parent.fields[23]?.let {
            setItems(it, true).map { child ->
                val c = child.requireUntaggedArray()
                require(c.size == 3) { "Child transaction must have three elements" }
                member(c[0], c[1], c[2], false)
            }
        } ?: emptyList()
        val ids = HashSet<String>()
        for (child in children) require(ids.add(child.bodyId.toHexString())) { "Duplicate child transaction body identity" }
        return DecodedTransactionBatch(raw, parent, children, valid)
    }

    internal fun member(
        body: CborDataItem,
        witnesses: CborDataItem,
        aux: CborDataItem?,
        top: Boolean,
        era: Int = 7
    ): DecodedTransactionMember {
        require(era in 1..7)
        val historical = era < 7
        val fields = sparse(
            body,
            if (historical) {
                (0..22).toSet()
            } else if (top) {
                topKeys
            } else {
                commonKeys
            }
        )
        require(fields.keys.containsAll(if (top) setOf(0, 1, 2) else setOf(0, 1))) { "Missing required transaction body field" }
        val witnessData = witnessSet(witnesses, era)
        val strictNonEmpty = era >= QueryTip.ERA_DIJKSTRA
        val inputs = inputs(fields.getValue(0), false, allowDuplicates = historical && fields.getValue(0).tag == null)
        val outputs = fields.getValue(1).requireUntaggedArray().map { output(it, era) }
        val collateral = fields[13]?.let { inputs(it, strictNonEmpty, allowDuplicates = historical && it.tag == null) } ?: emptyList()
        val references = fields[18]?.let { inputs(it, strictNonEmpty, allowDuplicates = historical && it.tag == null) } ?: emptyList()
        for (key in listOf(3, 8, 21)) fields[key]?.let(::coin)
        fields[22]?.let { require(coin(it).signum() > 0) { "Donation must be positive" } }
        fields[15]?.let { require(unsigned(it) <= BigInteger.ONE) { "Invalid network id" } }
        for (key in listOf(7, 11)) fields[key]?.let { require(byteString(it).size == 32) { "Invalid hash length at field $key" } }
        val certificates = fields[4]?.let {
            val entries = if (era < 6) it.requireUntaggedArray() else setItems(it, strictNonEmpty)
            entries.map { cert -> certificate(cert, historical) }
        } ?: emptyList()
        val proposals = fields[20]?.let { setItems(it, strictNonEmpty).map(::proposal) } ?: emptyList()
        val votes = fields[19]?.let { votes(it, strictNonEmpty) } ?: emptyList()
        val guardEntries = fields[14]?.let { guards(it, !historical) } ?: emptyList()
        val requiredGuardEntries = fields[24]?.let(::requiredGuards) ?: emptyList()
        return DecodedTransactionMember(
            body.hash256(),
            body,
            witnesses,
            aux,
            inputs,
            outputs,
            collateral,
            references,
            fields[16]?.let { output(it, era) },
            fields[2]?.let(::coin),
            fields[17]?.let(::coin),
            fields[5]?.let { if (strictNonEmpty) accountAmounts(it) else accountAmountsAllowEmpty(it, allowDuplicates = historical) } ?: emptyList(),
            fields[25]?.let(::accountAmounts) ?: emptyList(),
            fields[26]?.let(::intervals) ?: emptyList(),
            fields[27]?.let(::intervals) ?: emptyList(),
            fields[9]?.let { assets(it, true, era) } ?: emptyList(),
            witnessData,
            aux?.let(::nullable)?.let { auxiliary(it, era) },
            fields,
            certificates,
            votes,
            proposals,
            guardEntries,
            requiredGuardEntries
        )
    }

    private fun fixedBytes(
        item: CborDataItem,
        size: Int
    ): ByteArray = byteString(item).also { require(it.size == size) { "Invalid byte-string length" } }

    private fun decodedCredential(item: CborDataItem): DecodedCredential {
        credential(item)
        val p = item.requireUntaggedArray()
        return DecodedCredential(unsigned(p[0]).toInt(), byteString(p[1]))
    }

    private fun anchor(item: CborDataItem) {
        val a = item.requireUntaggedArray()
        require(a.size == 2 && a[0].requireUntaggedTextBytes().size <= 128)
        fixedBytes(a[1], 32)
    }

    private fun drep(item: CborDataItem) {
        val p = item.requireUntaggedArray()
        require(p.isNotEmpty())
        val kind = unsigned(p[0]).toInt()
        require(kind in 0..3 && p.size == if (kind < 2) 2 else 1)
        if (kind < 2) fixedBytes(p[1], 28)
    }

    private fun certificate(
        raw: CborDataItem,
        historical: Boolean
    ): DecodedCertificate {
        val p = raw.requireUntaggedArray()
        require(p.isNotEmpty())
        val tag = unsigned(p[0]).toInt()
        require(historical || tag !in setOf(0, 1, 5, 6)) { "Forbidden Dijkstra certificate $tag" }

        fun arity(n: Int) {
            require(p.size == n) { "Invalid certificate $tag" }
        }

        fun cred(i: Int) = decodedCredential(p[i])

        fun pool(i: Int) = fixedBytes(p[i], 28)

        fun optionalAnchor(i: Int): CborDataItem? = nullable(p[i])?.also(::anchor)
        return when (tag) {
            0, 1 -> {
                arity(2)
                DecodedCertificate(raw, tag, cred(1))
            }
            5 -> {
                arity(4)
                fixedBytes(p[1], 28)
                fixedBytes(p[2], 28)
                fixedBytes(p[3], 32)
                DecodedCertificate(raw, tag)
            }
            6 -> {
                arity(2)
                p[1].requireUntaggedArray()
                DecodedCertificate(raw, tag)
            }
            2 -> {
                arity(3)
                DecodedCertificate(raw, tag, cred(1), pool(2))
            }
            3 -> {
                require(p.size == 10 || p.size == 11) { "Invalid pool registration" }
                val hasBls = p.size == 11
                val bls = if (hasBls) nullable(p[3]) else null
                val key = bls?.requireUntaggedArray()?.also { require(it.size == 2) }
                val base = if (hasBls) 4 else 3
                val margin = p[base + 2].requireOutermostTag(30).requireUntaggedArray()
                require(margin.size == 2)
                val numerator = coin(margin[0])
                val denominator = coin(margin[1])
                require(denominator.signum() > 0 && numerator <= denominator)
                val ownersItem = p[base + 4]
                val allowDuplicateOwners = historical && ownersItem.tag == null
                val owners = setItems(ownersItem, false, allowDuplicates = allowDuplicateOwners).map { fixedBytes(it, 28) }
                if (!allowDuplicateOwners) {
                    require(owners.map { it.toHexString() }.toSet().size == owners.size)
                }
                p[base + 5].requireUntaggedArray().forEach(::relay)
                val metadata = nullable(p[base + 6])?.also {
                    val m = it.requireUntaggedArray()
                    require(m.size == 2 && m[0].requireUntaggedTextBytes().size <= 128)
                    byteString(m[1])
                }
                val blsPublicKey = key?.let { byteString(it[0]) }
                val blsProof = key?.let { byteString(it[1]) }
                if (blsPublicKey != null && blsProof != null) {
                    require(isValidBlsKeyAndProof(blsPublicKey, blsProof)) {
                        "Invalid BLS key/proof length (${blsPublicKey.size}/${blsProof.size})"
                    }
                }
                val params = DecodedPoolParameters(
                    pool(1),
                    fixedBytes(p[2], 32),
                    blsPublicKey,
                    blsProof,
                    coin(p[base]),
                    coin(p[base + 1]),
                    numerator,
                    denominator,
                    accountAddress(byteString(p[base + 3])),
                    owners,
                    p[base + 5],
                    metadata
                )
                DecodedCertificate(raw, tag, pool = params.operator, poolParameters = params)
            }
            4 -> {
                arity(3)
                DecodedCertificate(raw, tag, pool = pool(1), epoch = coin(p[2]))
            }
            7, 8, 17 -> {
                arity(3)
                DecodedCertificate(raw, tag, cred(1), amount = coin(p[2]))
            }
            9 -> {
                arity(3)
                drep(p[2])
                DecodedCertificate(raw, tag, cred(1), delegateRepresentative = p[2])
            }
            10 -> {
                arity(4)
                drep(p[3])
                DecodedCertificate(raw, tag, cred(1), pool(2), delegateRepresentative = p[3])
            }
            11 -> {
                arity(4)
                DecodedCertificate(raw, tag, cred(1), pool(2), coin(p[3]))
            }
            12 -> {
                arity(4)
                drep(p[2])
                DecodedCertificate(raw, tag, cred(1), amount = coin(p[3]), delegateRepresentative = p[2])
            }
            13 -> {
                arity(5)
                drep(p[3])
                DecodedCertificate(raw, tag, cred(1), pool(2), coin(p[4]), delegateRepresentative = p[3])
            }
            14 -> {
                arity(3)
                DecodedCertificate(raw, tag, cred(1), otherCredential = cred(2))
            }
            15, 18 -> {
                arity(3)
                DecodedCertificate(raw, tag, cred(1), anchor = optionalAnchor(2))
            }
            16 -> {
                arity(4)
                DecodedCertificate(raw, tag, cred(1), amount = coin(p[2]), anchor = optionalAnchor(3))
            }
            else -> throw IllegalArgumentException("Unknown certificate tag $tag")
        }
    }

    private fun relay(item: CborDataItem) {
        val p = item.requireUntaggedArray()
        require(p.isNotEmpty())

        fun port(s: CborDataItem) {
            nullable(s)?.let { require(unsigned(it) <= BigInteger.valueOf(65535)) }
        }

        fun dns(s: CborDataItem) {
            require(s.requireUntaggedTextBytes().size <= 128)
        }
        when (unsigned(p[0]).toInt()) {
            0 -> {
                require(p.size == 4)
                port(p[1])
                nullable(p[2])?.let { fixedBytes(it, 4) }
                nullable(p[3])?.let { fixedBytes(it, 16) }
            }
            1 -> {
                require(p.size == 3)
                port(p[1])
                dns(p[2])
            }
            2 -> {
                require(p.size == 2)
                dns(p[1])
            }
            else -> throw IllegalArgumentException("Unknown relay variant")
        }
    }

    private fun votes(
        item: CborDataItem,
        nonempty: Boolean = true,
    ): List<DecodedVote> {
        val result = mutableListOf<DecodedVote>()
        val voters = HashSet<String>()
        val entries = item.requireUntaggedEntries()
        require(!nonempty || entries.isNotEmpty())
        for ((voter, actions) in entries) {
            val v = voter.requireUntaggedArray()
            require(v.size == 2)
            val kind = unsigned(v[0])
            require(kind <= BigInteger.valueOf(4))
            val hash = fixedBytes(v[1], 28)
            require(voters.add("$kind:${hash.toHexString()}")) { "Duplicate voter" }
            val seen = HashSet<String>()
            val actionEntries = actions.requireUntaggedEntries()
            require(!nonempty || actionEntries.isNotEmpty())
            for ((action, procedure) in actionEntries) {
                val id = action.requireUntaggedArray()
                require(id.size == 2)
                val tx = fixedBytes(id[0], 32)
                val index = unsigned(id[1])
                require(index <= BigInteger.valueOf(65535))
                require(seen.add("${tx.toHexString()}:$index")) { "Duplicate governance action" }
                val vote = procedure.requireUntaggedArray()
                require(vote.size == 2)
                val choice = unsigned(vote[0])
                require(choice <= BigInteger.TWO)
                val a = nullable(vote[1])?.also(::anchor)
                result.add(DecodedVote(kind.toInt(), hash, tx, index.toInt(), choice.toInt(), a))
            }
        }
        return result
    }

    private fun proposal(raw: CborDataItem): DecodedProposal {
        val p = raw.requireUntaggedArray()
        require(p.size == 4)
        val action = p[2].requireUntaggedArray()
        require(action.isNotEmpty())
        val kind = unsigned(action[0])
        require(kind <= BigInteger.valueOf(6))
        require(action.size == listOf(4, 3, 3, 2, 5, 3, 1)[kind.toInt()]) { "Invalid governance action" }
        anchor(p[3])

        fun actionId(s: CborDataItem): DecodedGovernanceActionId? =
            nullable(s)?.let {
                val id = it.requireUntaggedArray()
                require(id.size == 2)
                val ix = unsigned(id[1])
                require(ix <= BigInteger.valueOf(65535))
                DecodedGovernanceActionId(fixedBytes(id[0], 32), ix.toInt())
            }

        fun hash(s: CborDataItem): ByteArray? = nullable(s)?.let { fixedBytes(it, 28) }
        val previous = if (kind.toInt() in listOf(0, 1, 3, 4, 5)) actionId(action[1]) else null
        var withdrawals = emptyList<DecodedAccountAmount>()
        var guardrail: ByteArray? = null
        var removed = emptyList<DecodedCredential>()
        var added = emptyList<DecodedCommitteeMember>()
        var numerator: BigInteger? = null
        var denominator: BigInteger? = null
        var parameters: CborDataItem? = null
        var constitution: CborDataItem? = null
        var major: BigInteger? = null
        var minor: BigInteger? = null
        when (kind.toInt()) {
            0 -> {
                protocolUpdate(action[2])
                parameters = action[2]
                guardrail = hash(action[3])
            }
            1 -> {
                val version = action[2].requireUntaggedArray()
                require(version.size == 2)
                major = unsigned(version[0])
                minor = unsigned(version[1])
                require(major <= BigInteger.valueOf(13) && minor.bitLength() <= 32)
            }
            2 -> {
                withdrawals = accountAmountsAllowEmpty(action[1])
                guardrail = hash(action[2])
            }
            4 -> {
                removed = setItems(action[2], false).map(::decodedCredential)
                val seen = HashSet<String>()
                added = action[3].requireUntaggedEntries().map { (credential, epoch) ->
                    val c = decodedCredential(credential)
                    require(seen.add("${c.kind}:${c.hash.toHexString()}"))
                    DecodedCommitteeMember(c, coin(epoch))
                }
                val ratio = action[4].requireOutermostTag(30).requireUntaggedArray()
                require(ratio.size == 2)
                numerator = coin(ratio[0])
                denominator = coin(ratio[1])
                require(denominator.signum() > 0 && numerator <= denominator)
            }
            5 -> {
                val c = action[2].requireUntaggedArray()
                require(c.size == 2)
                anchor(c[0])
                hash(c[1])
                constitution = action[2]
            }
        }
        return DecodedProposal(
            raw,
            coin(p[0]),
            accountAddress(byteString(p[1])),
            kind.toInt(),
            p[2],
            p[3],
            previous,
            withdrawals,
            guardrail,
            removed,
            added,
            numerator,
            denominator,
            parameters,
            constitution,
            major,
            minor
        )
    }

    private fun protocolUpdate(item: CborDataItem) {
        val allowed = (0..11).toSet() + (16..56).toSet()
        val fields = sparse(item, allowed)

        fun uint(
            s: CborDataItem,
            bits: Int,
            positive: Boolean = false
        ) {
            val n = unsigned(s)
            require(n.bitLength() <= bits && (!positive || n.signum() > 0))
        }

        fun ratio(
            s: CborDataItem,
            unit: Boolean = false,
            positive: Boolean = false
        ) {
            val r = s.requireOutermostTag(30).requireUntaggedArray()
            require(r.size == 2)
            val a = coin(r[0])
            val b = coin(r[1])
            require(b.signum() > 0 && (!positive || a.signum() > 0) && (!unit || a <= b))
        }

        fun units(s: CborDataItem) {
            val u = s.requireUntaggedArray()
            require(u.size == 2 && u.all { unsigned(it) <= maxInt64 })
        }
        for ((key, value) in fields) {
            when (key) {
                0, 1, 5, 6, 16, 17, 30, 31, 55, 56 -> coin(value)
                2, 3, 7, 22, 28, 29, 32, 34, 35, 40, 41, 42, 45, 46, 48, 49 -> uint(value, 32)
                36 -> uint(value, 32, true)
                4, 8, 23, 24, 27, 43, 51, 52 -> uint(value, 16)
                9, 33 -> ratio(value)
                10, 11, 39, 44, 54 -> ratio(value, unit = true)
                37, 50 -> ratio(value, positive = true)
                38 -> nullable(value)?.let { ratio(it) }
                53 -> nullable(value)?.let { uint(it, 32) }
                18 -> {
                    val models = sparse(value, (0..255).toSet())
                    models.values.forEach { model ->
                        model.requireUntaggedArray().forEach { n -> require(n.requireUntaggedInteger() in minInt64..maxInt64) }
                    }
                }
                19 -> {
                    val p = value.requireUntaggedArray()
                    require(p.size == 2)
                    p.forEach { ratio(it) }
                }
                20, 21, 47 -> units(value)
                25, 26 -> {
                    val thresholds = value.requireUntaggedArray()
                    require(thresholds.size == if (key == 25) 5 else 10)
                    thresholds.forEach { ratio(it, unit = true) }
                }
                else -> throw IllegalArgumentException("Unknown protocol parameter $key")
            }
        }
    }

    private fun sparse(
        item: CborDataItem,
        allowed: Set<Int>
    ): Map<Int, CborDataItem> {
        val result = LinkedHashMap<Int, CborDataItem>()
        for ((k, v) in item.requireUntaggedEntries()) {
            val n = unsigned(k)
            require(n.bitLength() <= 31) { "Invalid sparse field key" }
            val key = n.toInt()
            require(key in allowed) { "Unknown or forbidden field $key" }
            require(result.put(key, v) == null) { "Duplicate field $key" }
        }
        return result
    }

    private fun setItems(
        item: CborDataItem,
        nonempty: Boolean,
        allowDuplicates: Boolean = false,
    ): List<CborDataItem> {
        val items = (if (item.tag != null) item.requireOutermostTag(258) else item).requireUntaggedArray()
        require(!nonempty || items.isNotEmpty()) { "Empty set" }
        val seen = HashSet<String>()
        if (allowDuplicates) {
            return items.filter { seen.add(it.hash256().toHexString()) }
        }
        for (entry in items) require(seen.add(entry.hash256().toHexString())) { "Duplicate set item" }
        return items
    }

    private fun inputs(
        item: CborDataItem,
        nonempty: Boolean,
        allowDuplicates: Boolean = false,
    ): List<DecodedInput> {
        val seen = HashSet<String>()
        return setItems(item, nonempty, allowDuplicates).mapNotNull {
            val pair = it.requireUntaggedArray()
            require(pair.size == 2) { "Invalid input" }
            val hash = byteString(pair[0])
            require(hash.size == 32) { "Invalid input transaction id" }
            val index = unsigned(pair[1])
            require(index <= BigInteger.valueOf(65535)) { "Input index out of range" }
            val added = seen.add(hash.toHexString() + ":" + index)
            if (!added && !allowDuplicates) {
                throw IllegalArgumentException("Duplicate transaction input")
            }
            if (added) DecodedInput(hash, index.toInt()) else null
        }
    }

    private fun output(
        item: CborDataItem,
        era: Int
    ): DecodedOutput {
        val address: CborDataItem
        val value: CborDataItem
        val datum: CborDataItem?
        val script: CborDataItem?
        var datumKind: Int? = null
        var scriptDetails: DecodedScript? = null
        if (item.tag == null && item is CborArray) {
            val p = item
            require(p.size in 2..3) { "Invalid legacy output" }
            address = p[0]
            value = p[1]
            datum = p.getOrNull(2)
            script = null
            datum?.let {
                require(byteString(it).size == 32) { "Invalid datum hash" }
                datumKind = 0
            }
        } else {
            val p = sparse(item, setOf(0, 1, 2, 3))
            address = requireNotNull(p[0]) { "Missing output address" }
            value = requireNotNull(p[1]) { "Missing output value" }
            datum = p[2]
            script = p[3]
            datum?.let {
                val d = it.requireUntaggedArray()
                require(d.size == 2) { "Invalid datum option" }
                val kind = unsigned(d[0])
                require(kind <= BigInteger.ONE) { "Unknown datum option" }
                datumKind = kind.toInt()
                when (kind.toInt()) {
                    0 -> require(byteString(d[1]).size == 32) { "Invalid datum hash" }
                    1 -> plutusData(JormanagerCbor.decodeLedger(byteString(d[1].requireOutermostTag(24))))
                    else -> throw IllegalArgumentException("Unknown datum option")
                }
            }
            script?.let {
                val encoded = JormanagerCbor.decodeLedger(byteString(it.requireOutermostTag(24)))
                val parts = encoded.requireUntaggedArray()
                require(parts.size == 2)
                val language = unsigned(parts[0])
                require(language <= BigInteger.valueOf(4))
                if (language == BigInteger.ZERO) nativeScript(parts[1]) else byteString(parts[1])
                scriptDetails = DecodedScript(language.toInt(), parts[1])
            }
        }
        val amount: BigInteger
        val assetList: List<DecodedAsset>
        if (value.tag == null && value is CborArray) {
            val v = value
            require(v.size == 2) { "Invalid multiasset value" }
            amount = coin(v[0])
            assetList = assets(v[1], false, era)
        } else {
            amount = coin(value)
            assetList = emptyList()
        }
        return DecodedOutput(item, byteString(address), amount, assetList, datum, script, datumKind, scriptDetails)
    }

    private fun assets(
        item: CborDataItem,
        mint: Boolean,
        era: Int
    ): List<DecodedAsset> {
        val result = mutableListOf<DecodedAsset>()
        val allowDuplicateKeys = era < 6
        val policies = uniqueBytesMap(item, era >= 7, allowDuplicates = allowDuplicateKeys)
        for ((policy, names) in policies) {
            require(policy.size == 28) { "Invalid policy id" }
            for ((name, value) in uniqueBytesMap(names, era >= 7, allowDuplicates = allowDuplicateKeys)) {
                require(name.size <= 32) { "Asset name exceeds 32 bytes" }
                val quantity = value.requireUntaggedInteger()
                if (mint) {
                    require(quantity >= minInt64 && quantity <= maxInt64 && (era < 6 || quantity != BigInteger.ZERO)) { "Invalid mint quantity" }
                } else {
                    require(
                        value.majorType == CborMajorType.POSITIVE_INTEGER &&
                            quantity <= maxWord64 &&
                            (era < 6 || quantity.signum() > 0),
                    ) { "Invalid output asset quantity" }
                }
                if (quantity == BigInteger.ZERO) continue
                result.add(DecodedAsset(policy, name, quantity))
            }
        }
        return result
    }

    private fun accountAmounts(item: CborDataItem): List<DecodedAccountAmount> =
        uniqueBytesMap(item, true).map { (address, value) ->
            DecodedAccountAmount(accountAddress(address), coin(value))
        }

    private fun accountAmountsAllowEmpty(
        item: CborDataItem,
        allowDuplicates: Boolean = false,
    ): List<DecodedAccountAmount> =
        uniqueBytesMap(item, false, allowDuplicates = allowDuplicates).map { (address, value) ->
            DecodedAccountAmount(accountAddress(address), coin(value))
        }

    private fun intervals(item: CborDataItem): List<DecodedAccountInterval> =
        uniqueBytesMap(item, true).map { (address, value) ->
            accountAddress(address)
            if (value.tag == null && value is CborInteger && value.majorType == CborMajorType.POSITIVE_INTEGER) {
                DecodedAccountInterval(address, null, null, coin(value))
            } else {
                val bounds = value.requireUntaggedArray()
                require(bounds.size == 2) { "Invalid account interval" }
                val lower = nullable(bounds[0])?.let(::coin)
                val upper = nullable(bounds[1])?.let(::coin)
                require(lower != null || upper != null) { "Account interval has no bounds" }
                DecodedAccountInterval(address, lower, upper, null)
            }
        }

    private fun accountAddress(bytes: ByteArray): ByteArray {
        require(bytes.size == 29 && (bytes[0].toInt() and 0xee) == 0xe0) { "Invalid account address" }
        return bytes
    }

    private fun uniqueBytesMap(
        item: CborDataItem,
        nonempty: Boolean,
        allowDuplicates: Boolean = false,
    ): List<Pair<ByteArray, CborDataItem>> {
        val entries = item.requireUntaggedEntries()
        require(!nonempty || entries.isNotEmpty()) { "Empty map" }
        if (allowDuplicates) {
            val deduped = linkedMapOf<String, Pair<ByteArray, CborDataItem>>()
            for ((k, v) in entries) {
                val key = byteString(k)
                deduped[key.toHexString()] = key to v
            }
            return deduped.values.toList()
        }
        val keys = HashSet<String>()
        return entries.map { (k, v) ->
            val key = byteString(k)
            require(keys.add(key.toHexString())) { "Duplicate byte-string map key" }
            key to v
        }
    }

    private fun witnessSet(
        item: CborDataItem,
        era: Int,
    ): DecodedWitnessData {
        val strictNonEmpty = era >= QueryTip.ERA_DIJKSTRA
        val fields = sparse(item, (0..8).toSet())
        val scripts = mutableListOf<DecodedScript>()
        val datums = mutableListOf<CborDataItem>()
        val redeemers = mutableListOf<DecodedRedeemer>()
        for ((key, value) in fields) {
            if (key != 5) {
                val allowDuplicates =
                    era < QueryTip.ERA_CONWAY ||
                        (era == QueryTip.ERA_CONWAY && key in nonStrictConwayWitnessKeys)
                val entries = setItems(value, strictNonEmpty, allowDuplicates = allowDuplicates)
                when (key) {
                    1, 3, 6, 7, 8 -> {
                        val language = when (key) {
                            1 -> 0
                            3 -> 1
                            6 -> 2
                            7 -> 3
                            else -> 4
                        }
                        entries.forEach {
                            if (language == 0) nativeScript(it) else byteString(it)
                            scripts.add(DecodedScript(language, it))
                        }
                    }
                    4 -> {
                        entries.forEach(::plutusData)
                        datums.addAll(entries)
                    }
                    0, 2 -> entries.forEach {
                        val witness = it.requireUntaggedArray()
                        require(witness.size == if (key == 0) 2 else 4) { "Invalid key witness" }
                        require(byteString(witness[0]).size == 32 && byteString(witness[1]).size == 64) { "Invalid key witness length" }
                        if (key == 2) {
                            require(byteString(witness[2]).size == 32) { "Invalid bootstrap chain code" }
                            byteString(witness[3])
                        }
                    }
                }
            } else {
                if (!strictNonEmpty && value.tag == null && value is CborArray) {
                    for (entry in value) {
                        val p = entry.requireUntaggedArray()
                        require(p.size == 4)
                        val tag = unsigned(p[0])
                        val index = unsigned(p[1])
                        require(tag <= BigInteger.valueOf(5) && index.bitLength() <= 32)
                        val units = p[3].requireUntaggedArray()
                        require(units.size == 2 && units.all { unsigned(it) <= maxInt64 })
                        plutusData(p[2])
                        redeemers.add(DecodedRedeemer(tag.toInt(), index, p[2], unsigned(units[0]), unsigned(units[1])))
                    }
                    continue
                }
                val entries = value.requireUntaggedEntries()
                require(!strictNonEmpty || entries.isNotEmpty()) { "Empty redeemers" }
                val byPointer = LinkedHashMap<Pair<Int, BigInteger>, DecodedRedeemer>()
                for ((pointer, payload) in entries) {
                    val p = pointer.requireUntaggedArray()
                    require(p.size == 2) { "Invalid redeemer pointer" }
                    val tag = unsigned(p[0])
                    val index = unsigned(p[1])
                    require(tag <= BigInteger.valueOf(6) && index.bitLength() <= 32) { "Invalid redeemer pointer" }
                    val data = payload.requireUntaggedArray()
                    require(data.size == 2) { "Invalid redeemer" }
                    val units = data[1].requireUntaggedArray()
                    require(units.size == 2 && units.all { unsigned(it) <= maxInt64 }) { "Invalid execution units" }
                    plutusData(data[0])
                    val previous =
                        byPointer.put(
                            tag.toInt() to index,
                            DecodedRedeemer(tag.toInt(), index, data[0], unsigned(units[0]), unsigned(units[1])),
                        )
                    require(!strictNonEmpty || previous == null) { "Duplicate redeemer pointer" }
                }
                redeemers.addAll(byPointer.values)
            }
        }
        return DecodedWitnessData(scripts, datums, redeemers)
    }

    private fun nativeScript(root: CborDataItem) {
        val pending = ArrayDeque<CborDataItem>()
        pending.addLast(root)
        while (pending.isNotEmpty()) {
            val p = pending.removeLast().requireUntaggedArray()
            require(p.isNotEmpty()) { "Empty native script" }
            val kind = unsigned(p[0])
            require(kind <= BigInteger.valueOf(6)) { "Unknown native script variant" }
            when (kind.toInt()) {
                0 -> require(p.size == 2 && byteString(p[1]).size == 28) { "Invalid native key script" }
                1, 2 -> {
                    require(p.size == 2)
                    pending.addAll(p[1].requireUntaggedArray())
                }
                3 -> {
                    require(p.size == 3)
                    val threshold = p[1].requireUntaggedInteger()
                    require(threshold >= minInt64 && threshold <= maxInt64)
                    pending.addAll(p[2].requireUntaggedArray())
                }
                4, 5 -> {
                    require(p.size == 2)
                    coin(p[1])
                }
                6 -> {
                    require(p.size == 2)
                    credential(p[1])
                }
                else -> throw IllegalArgumentException("Unknown native script variant")
            }
        }
    }

    private fun credential(item: CborDataItem) {
        val p = item.requireUntaggedArray()
        require(p.size == 2 && unsigned(p[0]) <= BigInteger.ONE && byteString(p[1]).size == 28) { "Invalid credential" }
    }

    private fun guards(
        item: CborDataItem,
        nonempty: Boolean
    ): List<DecodedCredential> {
        val allowDuplicates = !nonempty && item.tag == null
        val entries = setItems(item, nonempty, allowDuplicates = allowDuplicates)
        val credentials = entries.firstOrNull()?.let { it.tag == null && it is CborArray } == true
        val result = mutableListOf<DecodedCredential>()
        val seen = HashSet<String>()
        for (entry in entries) {
            val identity = if (credentials) {
                credential(entry)
                val p = entry.requireUntaggedArray()
                unsigned(p[0]).toString() + ":" + byteString(p[1]).toHexString()
            } else {
                val hash = byteString(entry)
                require(hash.size == 28) { "Invalid guard key hash" }
                "0:" + hash.toHexString()
            }
            if (!seen.add(identity)) {
                if (allowDuplicates) continue
                throw IllegalArgumentException("Duplicate guard")
            }
            result.add(if (credentials) decodedCredential(entry) else DecodedCredential(0, byteString(entry)))
        }
        return result
    }

    private fun requiredGuards(item: CborDataItem): List<DecodedRequiredGuard> {
        val entries = item.requireUntaggedEntries()
        require(entries.isNotEmpty()) { "Empty required guards" }
        val seen = HashSet<String>()
        val result = mutableListOf<DecodedRequiredGuard>()
        for ((key, value) in entries) {
            credential(key)
            val parts = key.requireUntaggedArray()
            val identity = unsigned(parts[0]).toString() + ":" + byteString(parts[1]).toHexString()
            require(seen.add(identity)) { "Duplicate required guard" }
            nullable(value)?.let(::plutusData)
            result.add(DecodedRequiredGuard(decodedCredential(key), nullable(value)))
        }
        return result
    }

    private fun plutusData(root: CborDataItem) {
        val pending = ArrayDeque<CborDataItem>()
        pending.addLast(root)
        while (pending.isNotEmpty()) {
            val item = pending.removeLast()
            if (item.tag != null) {
                val tag = requireNotNull(CborTag.outermostTag(item)).toULong()
                val inner = CborTag.untag(item)
                when {
                    tag == 2uL || tag == 3uL -> {
                        require(inner.tag == null && inner is CborByteString) { "Invalid Plutus bignum payload" }
                        // CBOR tag 2/3 bignums encode arbitrary-precision Plutus I integers,
                        // which are not subject to the 64-byte B ByteString chunk limit.
                        inner.toByteArray()
                    }
                    tag == 102uL -> {
                        val p = inner.requireUntaggedArray()
                        require(p.size == 2)
                        coin(p[0])
                        pending.addAll(p[1].requireUntaggedArray())
                    }
                    tag in 121uL..127uL || tag in 1280uL..1400uL ->
                        pending.addAll(inner.requireUntaggedArray())
                    else -> throw IllegalArgumentException("Unknown Plutus data tag $tag")
                }
            } else {
                when (item) {
                    is CborInteger -> item.value
                    is CborByteString -> {
                        if (item.chunked) {
                            item.chunkItems().forEach { require(it.byteLength <= 64L) }
                        } else {
                            require(item.byteLength <= 64L)
                        }
                    }
                    is CborArray -> pending.addAll(item)
                    is CborMap -> {
                        for ((k, v) in item.entryPairs) {
                            pending.addLast(k)
                            pending.addLast(v)
                        }
                    }
                    else -> throw IllegalArgumentException("Invalid Plutus data")
                }
            }
        }
    }

    private fun auxiliary(
        item: CborDataItem,
        era: Int = QueryTip.ERA_DIJKSTRA,
    ): DecodedAuxiliaryData {
        var metadata: CborDataItem? = null
        val scripts = mutableListOf<DecodedScript>()

        fun addScripts(
            language: Int,
            items: CborDataItem
        ) {
            for (script in items.requireUntaggedArray()) {
                if (language == 0) nativeScript(script) else byteString(script)
                scripts.add(DecodedScript(language, script))
            }
        }
        when {
            item.tag != null -> {
                val fields = sparse(item.requireOutermostTag(259), (0..5).toSet())
                metadata = fields[0]
                for (key in 1..5) fields[key]?.let { addScripts(key - 1, it) }
            }
            item is CborMap -> metadata = item
            item is CborArray -> {
                require(item.size == 2) { "Invalid auxiliary data array" }
                metadata = item[0]
                addScripts(0, item[1])
            }
            else -> throw IllegalArgumentException("Invalid auxiliary data")
        }
        metadata?.let { entries ->
            val labels = HashSet<BigInteger>()
            for ((key, value) in entries.requireUntaggedEntries()) {
                val label = coin(key)
                require(era < QueryTip.ERA_DIJKSTRA || labels.add(label)) { "Duplicate metadata label" }
                metadatum(value, era)
            }
        }
        return DecodedAuxiliaryData(metadata, scripts)
    }

    private fun metadatum(
        value: CborDataItem,
        era: Int,
    ) {
        val pending = ArrayDeque<CborDataItem>()
        pending.addLast(value)
        while (pending.isNotEmpty()) {
            val item = pending.removeLast()
            if (item.tag != null) throw IllegalArgumentException("Invalid metadata")
            when (item) {
                is CborInteger -> item.value
                is CborByteString -> require(era < QueryTip.ERA_ALLEGRA || item.byteLength <= 64L) { "Metadata string exceeds 64 bytes" }
                is CborTextString -> require(era < QueryTip.ERA_ALLEGRA || item.value.toByteArray(Charsets.UTF_8).size <= 64) { "Metadata string exceeds 64 bytes" }
                is CborArray -> pending.addAll(item)
                is CborMap -> {
                    for ((k, v) in item.entryPairs) {
                        pending.addLast(k)
                        pending.addLast(v)
                    }
                }
                else -> throw IllegalArgumentException("Invalid metadata")
            }
        }
    }

    private fun nullable(item: CborDataItem): CborDataItem? = if (item.isUntaggedNull()) null else item

    private fun byteString(item: CborDataItem): ByteArray = item.requireUntaggedBytes { "Expected bytes" }

    private fun unsigned(item: CborDataItem): BigInteger = item.requireUntaggedUnsigned { "Expected unsigned integer" }

    private fun coin(item: CborDataItem): BigInteger = unsigned(item).also { require(it <= maxWord64) { "Coin exceeds uint64" } }
}
