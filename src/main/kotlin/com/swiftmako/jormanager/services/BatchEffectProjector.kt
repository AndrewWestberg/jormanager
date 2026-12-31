package com.swiftmako.jormanager.services

import tools.jackson.databind.ObjectMapper
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.*
import com.swiftmako.jormanager.repositories.LedgerRepository
import com.swiftmako.jormanager.repositories.LedgerRepository.ProjectionContext.PendingInput
import com.swiftmako.jormanager.repositories.LedgerRepository.ProjectionContext.PendingData
import com.swiftmako.jormanager.tables.*
import com.swiftmako.jormanager.utils.hash256
import com.swiftmako.jormanager.utils.isUntaggedNull
import com.swiftmako.jormanager.utils.rawBytes
import com.swiftmako.jormanager.utils.requireUntaggedInteger
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.springframework.stereotype.Component
import java.math.BigInteger
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString

/** Applies node-adopted outcomes, not a second consensus or script validator. All calls share the chain transaction. */
@Component
class BatchEffectProjector(
    private val json: ObjectMapper
) {
    // Exposed 1.6.1 otherwise appends the named sequence only to the final multi-row VALUES tuple.
    private val nextOccurrenceId = org.jetbrains.exposed.v1.core
        .Sequence("hibernate_sequence")
        .nextLongVal()

    fun apply(
        context: LedgerRepository.ProjectionContext,
        batch: DecodedTransactionBatch,
        position: Int,
        source: String,
        applicationOrdinal: Int,
        fullHash: ByteArray? = null
    ): Long {
        val network = context.network
        val inclusion = context.inclusion
        val valid = requireNotNull(batch.isValid) { "A submission is not an adopted batch" }
        val existing = if (context.isNewInclusion) {
            null
        } else {
            TransactionBatchesTable
                .select(TransactionBatchesTable.id)
                .where {
                    (TransactionBatchesTable.inclusion eq inclusion) and (TransactionBatchesTable.sourceKind eq source) and (TransactionBatchesTable.position eq position)
                }.singleOrNull()
        }
        val batchId = existing?.get(TransactionBatchesTable.id)?.value ?: TransactionBatchesTable
            .insertReturning(returning = listOf(TransactionBatchesTable.id)) {
                it[TransactionBatchesTable.inclusion] = inclusion
                it[TransactionBatchesTable.sourceKind] = source
                it[TransactionBatchesTable.position] = position
                it[TransactionBatchesTable.applicationOrdinal] = applicationOrdinal
                it[TransactionBatchesTable.valid] = valid
                it[raw] = batch.raw.rawBytes()
                it[TransactionBatchesTable.fullHash] = fullHash
            }.single()[TransactionBatchesTable.id]
            .value
        val parentId = member(context, batchId, batch.parent, null, null, batch.children.size, valid)
        val childIds = batch.children.mapIndexed { index, child -> member(context, batchId, child, parentId, index, index, valid) }
        val ordered = batch.children.zip(childIds) + (batch.parent to parentId)
        val batchIds = ordered.map { it.first.bodyId.toHexString() }.toSet()
        // A member cannot spend an output created in this same batch, even if it was processed earlier.
        ordered.forEach { (tx, _) -> require(tx.inputs.none { it.transactionId.toHexString() in batchIds }) { "Same-batch spending reference" } }
        val checkpoints = BatchAccountCheckpoints(batch)
        for ((tx, memberId) in ordered) {
            inputs(context, memberId, tx, valid)
            tx.outputs.forEachIndexed { index, output -> LedgerRepository.createOutput(context, memberId, tx.bodyId, index, output, false, valid) }
            tx.collateralReturn?.let { LedgerRepository.createOutput(context, memberId, tx.bodyId, tx.outputs.size, it, true, !valid) }
            data(context, memberId, tx, valid)
            var effectPosition = 0

            fun effect(
                kind: String,
                address: ByteArray,
                amount: BigInteger?,
                lower: BigInteger? = null,
                upper: BigInteger? = null
            ) {
                val index = effectPosition++
                if (context.isNewInclusion || AccountEffectsTable.selectAll().where { (AccountEffectsTable.member eq memberId) and (AccountEffectsTable.position eq index) }.empty()) {
                    AccountEffectsTable.insert {
                        it[member] = memberId
                        it[AccountEffectsTable.position] = index
                        it[account] = address
                        it[AccountEffectsTable.kind] = kind
                        it[AccountEffectsTable.amount] = amount?.toBigDecimal()
                        it[AccountEffectsTable.lower] = lower?.toBigDecimal()
                        it[AccountEffectsTable.upper] = upper?.toBigDecimal()
                        it[effective] = valid
                    }
                }
                if (valid && amount != null && kind in setOf("WITHDRAWAL", "DIRECT_DEPOSIT", "DONATION")) {
                    // These are category totals, not a fabricated reward balance: epochs also change account balances.
                    val previous = state(network, kind, address)?.get(DerivedAccountGovernanceStatesTable.value)?.toBigInteger() ?: BigInteger.ZERO
                    project(network, inclusion, memberId, kind, address, (previous + amount).toString(), context.nextSequence++)
                }
            }
            tx.startingAccountIntervals.forEach {
                if (valid) checkpoints.starting(it)
                effect("STARTING_INTERVAL", it.address, it.exact, it.lowerInclusive, it.upperExclusive)
            }
            tx.accountIntervals.forEach {
                if (valid) checkpoints.current(it)
                effect("CURRENT_INTERVAL", it.address, it.exact, it.lowerInclusive, it.upperExclusive)
            }
            tx.withdrawals.forEach {
                if (valid) checkpoints.withdraw(it.address, it.amount)
                effect("WITHDRAWAL", it.address, it.amount)
            }
            tx.certificates.forEachIndexed { index, certificate ->
                certificate(context, memberId, index, certificate, valid)
                certificate.credential?.let { credential ->
                    val key = byteArrayOf(credential.kind.toByte()) + credential.hash
                    val kind = when (certificate.kind) {
                        7, 11, 12, 13, 16 -> "REGISTRATION_DEPOSIT"
                        8, 17 -> "REGISTRATION_REFUND"
                        else -> null
                    }
                    if (kind != null) effect(kind, key, certificate.amount)
                }
            }
            tx.directDeposits.forEach {
                if (valid) checkpoints.deposit(it.address, it.amount)
                effect("DIRECT_DEPOSIT", it.address, it.amount)
            }
            tx.fields[22]?.let { effect("DONATION", byteArrayOf(), it.requireUntaggedInteger()) }
            tx.votes.forEachIndexed { index, vote ->
                val (key, typed) = voteProjection(vote)
                governance(context, memberId, index, "VOTE", key, null, requireNotNull(tx.fields[19]), typed, valid)
                if (valid) project(network, inclusion, memberId, "VOTE", key, json.writeValueAsString(typed), context.nextSequence++)
            }
            tx.proposals.forEachIndexed { index, proposal ->
                val (key, typed) = proposalProjection(tx.bodyId, index, proposal)
                governance(context, memberId, index, "PROPOSAL", key, proposal.deposit, proposal.raw, typed, valid)
                if (valid) project(network, inclusion, memberId, "PROPOSAL", key, json.writeValueAsString(typed), context.nextSequence++)
            }
        }
        return batchId
    }

    /**
     * Fast-catchup projection for historical blocks beyond the archival and spent-UTxO retention
     * cutoff. Nets out intra-batch UTxO creation/spending in memory, directly deletes externally
     * spent UTxOs, bulk-inserts surviving UTxOs/assets, and bulk-upserts derived governance states.
     */
    internal fun applyFastCatchupBatch(
        network: String,
        inclusionId: Long,
        blocks: List<Triple<BigInteger, BigInteger, DecodedLedgerBlock>>,
    ) {
        val createdOutputs = LinkedHashMap<Pair<String, Int>, LedgerRepository.FastCreatedOutput>()
        val externalSpends = LinkedHashSet<Pair<String, Int>>()
        val governanceDeltas = LinkedHashMap<Pair<String, LedgerRepository.ByteArrayKey>, BigInteger>()
        val governanceOverwrites = LinkedHashMap<Pair<String, LedgerRepository.ByteArrayKey>, String>()

        fun addDelta(
            kind: String,
            address: ByteArray,
            amount: BigInteger,
        ) {
            val key = kind to LedgerRepository.ByteArrayKey(address)
            governanceDeltas[key] = (governanceDeltas[key] ?: BigInteger.ZERO) + amount
        }

        fun spendInput(input: DecodedInput) {
            val ref = input.transactionId.toHexString() to input.index
            if (createdOutputs.remove(ref) == null) {
                if (!externalSpends.add(ref)) {
                    throw IllegalStateException("Referenced input is outside complete indexed coverage")
                }
            }
        }

        for ((height, slot, decoded) in blocks) {
            val heightDecimal = height.toBigDecimal()
            val slotDecimal = slot.toBigDecimal()
            for (batch in decoded.transactions) {
                val valid = requireNotNull(batch.isValid) { "A submission is not an adopted batch" }
                val ordered = batch.children + batch.parent
                val batchIds = ordered.map { it.bodyId.toHexString() }.toSet()
                ordered.forEach { tx -> require(tx.inputs.none { it.transactionId.toHexString() in batchIds }) { "Same-batch spending reference" } }
                val checkpoints = BatchAccountCheckpoints(batch)

                for (tx in ordered) {
                    val txIdHex = tx.bodyId.toHexString()
                    if (valid) {
                        tx.inputs.forEach(::spendInput)
                        tx.outputs.forEachIndexed { index, output ->
                            val ref = txIdHex to index
                            check(ref !in createdOutputs) { "Duplicate adopted output reference" }
                            createdOutputs[ref] =
                                LedgerRepository.FastCreatedOutput(
                                    txId = txIdHex,
                                    txIx = index,
                                    addressBytes = output.address,
                                    addressText = LedgerRepository.addressText(output.address),
                                    coin = output.coin,
                                    assets = output.assets,
                                    blockCreated = heightDecimal,
                                    slotCreated = slotDecimal,
                                )
                        }
                    } else {
                        tx.collateralInputs.forEach(::spendInput)
                        tx.collateralReturn?.let { output ->
                            val ref = txIdHex to tx.outputs.size
                            check(ref !in createdOutputs) { "Duplicate adopted output reference" }
                            createdOutputs[ref] =
                                LedgerRepository.FastCreatedOutput(
                                    txId = txIdHex,
                                    txIx = tx.outputs.size,
                                    addressBytes = output.address,
                                    addressText = LedgerRepository.addressText(output.address),
                                    coin = output.coin,
                                    assets = output.assets,
                                    blockCreated = heightDecimal,
                                    slotCreated = slotDecimal,
                                )
                        }
                    }

                    if (valid) {
                        tx.startingAccountIntervals.forEach { checkpoints.starting(it) }
                        tx.accountIntervals.forEach { checkpoints.current(it) }
                        tx.withdrawals.forEach {
                            checkpoints.withdraw(it.address, it.amount)
                            addDelta("WITHDRAWAL", it.address, it.amount)
                        }
                        tx.certificates.forEach { cert ->
                            val (family, key, typed) = certificateProjection(cert)
                            governanceOverwrites[family to LedgerRepository.ByteArrayKey(key)] = json.writeValueAsString(typed)
                            if (cert.kind == 3) {
                                governanceOverwrites["POOL_RETIREMENT" to LedgerRepository.ByteArrayKey(key)] = "null"
                            }
                        }
                        tx.directDeposits.forEach {
                            checkpoints.deposit(it.address, it.amount)
                            addDelta("DIRECT_DEPOSIT", it.address, it.amount)
                        }
                        tx.fields[22]?.let { addDelta("DONATION", byteArrayOf(), it.requireUntaggedInteger()) }
                        tx.votes.forEach { vote ->
                            val (key, typed) = voteProjection(vote)
                            governanceOverwrites["VOTE" to LedgerRepository.ByteArrayKey(key)] = json.writeValueAsString(typed)
                        }
                        tx.proposals.forEachIndexed { index, proposal ->
                            val (key, typed) = proposalProjection(tx.bodyId, index, proposal)
                            governanceOverwrites["PROPOSAL" to LedgerRepository.ByteArrayKey(key)] = json.writeValueAsString(typed)
                        }
                    }
                }
            }
        }

        if (externalSpends.isNotEmpty()) {
            val deleted = LedgerRepository.deleteSpentBatch(network, externalSpends)
            if (deleted != externalSpends.size) {
                throw IllegalStateException("Referenced input is outside complete indexed coverage")
            }
        }

        val survivingOutputs = createdOutputs.values.toList()
        if (survivingOutputs.isNotEmpty()) {
            val distinctAddresses = HashMap<String, ByteArray>(survivingOutputs.size)
            val distinctAssets = HashSet<Pair<String, String>>()
            for (output in survivingOutputs) {
                distinctAddresses.putIfAbsent(output.addressText, output.addressBytes)
                for (asset in output.assets) {
                    distinctAssets.add(asset.policy.toHexString() to asset.name.toHexString())
                }
            }
            val addressIds = LedgerRepository.resolveAddressIdsBatch(distinctAddresses)
            val assetIds = LedgerRepository.resolveAssetIdsBatch(distinctAssets)
            LedgerRepository.insertLiveUtxosBatch(network, survivingOutputs, addressIds, assetIds)
        }

        if (governanceDeltas.isNotEmpty() || governanceOverwrites.isNotEmpty()) {
            LedgerRepository.upsertGovernanceStatesBatch(network, inclusionId, governanceDeltas, governanceOverwrites)
        }
    }

    private fun member(
        context: LedgerRepository.ProjectionContext,
        batch: Long,
        tx: DecodedTransactionMember,
        parent: Long?,
        childPosition: Int?,
        ordinal: Int,
        valid: Boolean
    ): Long =
        (
            if (context.isNewInclusion) {
                null
            } else {
                TransactionMembersTable
                    .select(TransactionMembersTable.id)
                    .where { (TransactionMembersTable.batch eq batch) and (TransactionMembersTable.txId eq tx.bodyId) }
                    .singleOrNull()
                    ?.get(TransactionMembersTable.id)
                    ?.value
            }
        ) ?: TransactionMembersTable
            .insertReturning(returning = listOf(TransactionMembersTable.id)) {
                it[TransactionMembersTable.batch] = batch
                it[txId] = tx.bodyId
                it[TransactionMembersTable.parent] = parent
                it[TransactionMembersTable.childPosition] = childPosition
                it[processingOrdinal] = ordinal
                it[rawBody] = tx.body.rawBytes()
                it[rawWitnesses] = tx.witnesses.rawBytes()
                it[rawAuxiliary] = tx.auxiliaryData?.rawBytes()
                it[auxiliaryPresence] = if (tx.auxiliaryData == null) {
                    "absent"
                } else if (tx.auxiliaryData.isUntaggedNull()) {
                    "null"
                } else {
                    "present"
                }
                it[fee] = tx.fee?.toBigDecimal()
                it[effective] = valid
            }.single()[TransactionMembersTable.id]
            .value

    private fun inputs(
        context: LedgerRepository.ProjectionContext,
        member: Long,
        tx: DecodedTransactionMember,
        valid: Boolean
    ) {
        if (tx.inputs.isEmpty() && tx.referenceInputs.isEmpty() && tx.collateralInputs.isEmpty()) return
        val existing = if (context.isNewInclusion) {
            emptyMap()
        } else {
            InputOccurrencesTable
                .select(InputOccurrencesTable.id, InputOccurrencesTable.role, InputOccurrencesTable.position)
                .where { InputOccurrencesTable.member eq member }
                .associate { (it[InputOccurrencesTable.role] to it[InputOccurrencesTable.position]) to it[InputOccurrencesTable.id] }
        }

        fun process(
            inputs: List<DecodedInput>,
            role: String,
            effective: Boolean
        ) {
            inputs.forEachIndexed { position, input ->
                val resolved = if (effective) {
                    LedgerRepository.spend(context, input.transactionId, input.index)
                } else {
                    LedgerRepository.currentOutput(context.network, input.transactionId, input.index)?.get(LedgerUtxosTable.outputOccurrenceId)
                }
                val id = existing[role to position]
                if (id == null) {
                    context.pendingInputs.add(PendingInput(member, input, role, position, effective, resolved))
                    if (context.pendingInputs.size == 256) flushInputs(context)
                } else {
                    InputOccurrencesTable.update({ InputOccurrencesTable.id eq id }) { it[resolvedOutput] = resolved }
                }
            }
        }
        process(tx.inputs, "spending", valid)
        process(tx.referenceInputs, "reference", false)
        process(tx.collateralInputs, "collateral", !valid)
        if (!context.isNewInclusion) flushInputs(context)
    }

    private fun data(
        context: LedgerRepository.ProjectionContext,
        member: Long,
        tx: DecodedTransactionMember,
        effective: Boolean
    ) {
        data class Pending(
            val family: String,
            val position: Int,
            val raw: CborDataItem,
            val typed: Any?
        )
        val rows = mutableListOf<Pending>()

        fun save(
            family: String,
            index: Int,
            raw: CborDataItem,
            typed: Any?
        ) {
            rows.add(Pending(family, index, raw, typed))
        }
        val families = mapOf(3 to "validityEnd", 4 to "certificates", 5 to "withdrawals", 7 to "auxiliaryHash", 8 to "validityStart", 9 to "mint", 11 to "scriptIntegrityHash", 14 to "guards", 15 to "network", 17 to "totalCollateral", 19 to "votes", 20 to "proposals", 21 to "treasury", 22 to "donation", 24 to "requiredGuards", 25 to "directDeposits", 26 to "accountIntervals", 27 to "startingAccountIntervals")
        tx.fields.forEach { (key, value) -> families[key]?.let { save(it, 0, value, cborValue(value)) } }
        tx.witnessData.scripts.forEachIndexed { index, script -> save("script", index, script.raw, mapOf("language" to script.language, "value" to cborValue(script.raw))) }
        tx.witnessData.datums.forEachIndexed { index, datum -> save("datum", index, datum, cborValue(datum)) }
        tx.witnessData.redeemers.forEachIndexed { index, redeemer -> save("redeemer", index, redeemer.data, mapOf("purpose" to redeemer.purpose, "index" to redeemer.index.toString(), "memory" to redeemer.memory.toString(), "steps" to redeemer.steps.toString(), "data" to cborValue(redeemer.data))) }
        tx.auxiliary?.metadata?.let { save("metadata", 0, it, cborValue(it)) }
        tx.auxiliary?.scripts?.forEachIndexed { index, script -> save("auxiliaryScript", index, script.raw, mapOf("language" to script.language, "value" to cborValue(script.raw))) }
        if (rows.isEmpty()) return
        val existing = if (context.isNewInclusion) {
            emptySet()
        } else {
            MemberDataTable
                .select(MemberDataTable.family, MemberDataTable.position)
                .where { MemberDataTable.member eq member }
                .map { it[MemberDataTable.family] to it[MemberDataTable.position] }
                .toSet()
        }
        rows.forEach { row ->
            if ((row.family to row.position) !in existing) {
                context.pendingData.add(PendingData(member, row.family, row.position, row.raw, json.writeValueAsString(row.typed), effective))
                if (context.pendingData.size == 256) flushData(context)
            }
        }
        if (!context.isNewInclusion) flushData(context)
    }

    // Only append-only history is deferred; live spends and output creation remain ordered.
    internal fun flushHistory(context: LedgerRepository.ProjectionContext) {
        flushInputs(context)
        flushData(context)
    }

    private fun flushInputs(context: LedgerRepository.ProjectionContext) {
        if (context.pendingInputs.isEmpty()) return
        InputOccurrencesTable.batchInsert(context.pendingInputs, useMultiRowValues = true, shouldReturnGeneratedValues = false) { row ->
            this[InputOccurrencesTable.id] = nextOccurrenceId
            this[InputOccurrencesTable.member] = row.member
            this[InputOccurrencesTable.role] = row.role
            this[InputOccurrencesTable.position] = row.position
            this[InputOccurrencesTable.txId] = row.input.transactionId
            this[InputOccurrencesTable.index] = row.input.index
            this[InputOccurrencesTable.resolvedOutput] = row.resolved
            this[InputOccurrencesTable.effective] = row.effective
        }
        context.pendingInputs.clear()
    }

    private fun flushData(context: LedgerRepository.ProjectionContext) {
        if (context.pendingData.isEmpty()) return
        MemberDataTable.batchInsert(context.pendingData, useMultiRowValues = true, shouldReturnGeneratedValues = false) { row ->
            this[MemberDataTable.id] = nextOccurrenceId
            this[MemberDataTable.member] = row.member
            this[MemberDataTable.family] = row.family
            this[MemberDataTable.position] = row.position
            this[MemberDataTable.raw] = row.raw.rawBytes()
            this[MemberDataTable.typed] = row.typed
            this[MemberDataTable.effective] = row.effective
        }
        context.pendingData.clear()
    }

    private fun certificateProjection(cert: DecodedCertificate): Triple<String, ByteArray, Map<String, Any?>> {
        val credential = cert.credential?.let { byteArrayOf(it.kind.toByte()) + it.hash }
        val key = cert.pool ?: credential ?: cert.raw.hash256()
        val typed = linkedMapOf<String, Any?>("tag" to cert.kind, "credential" to credential?.toHexString(), "pool" to cert.pool?.toHexString(), "amount" to cert.amount?.toString(), "epoch" to cert.epoch?.toString(), "payload" to cborValue(cert.raw))
        cert.poolParameters?.let { pool -> typed["poolParameters"] = mapOf("operator" to pool.operator.toHexString(), "vrf" to pool.vrf.toHexString(), "blsPublicKey" to pool.blsPublicKey?.toHexString(), "blsProof" to pool.blsProof?.toHexString(), "pledge" to pool.pledge.toString(), "cost" to pool.cost.toString(), "marginNumerator" to pool.marginNumerator.toString(), "marginDenominator" to pool.marginDenominator.toString(), "rewardAccount" to pool.rewardAccount.toHexString(), "owners" to pool.owners.map { it.toHexString() }, "relays" to cborValue(pool.relays), "metadata" to pool.metadata?.let(::cborValue)) }
        // Registration intent and scheduled retirement are distinct from epoch-bound activation/refund.
        val family = when (cert.kind) {
            3 -> "POOL_REGISTRATION"
            4 -> "POOL_RETIREMENT"
            0, 7, 11, 12, 13 -> "STAKE_REGISTRATION"
            1, 8 -> "STAKE_DEREGISTRATION"
            2, 9, 10 -> "STAKE_DELEGATION"
            14, 15 -> "COMMITTEE"
            16, 17, 18 -> "DREP"
            else -> "CERTIFICATE_${cert.kind}"
        }
        return Triple(family, key, typed)
    }

    private fun voteProjection(vote: DecodedVote): Pair<ByteArray, Map<String, Any?>> {
        val key = byteArrayOf(vote.voterKind.toByte()) + vote.voterHash + vote.actionTransactionId + byteArrayOf((vote.actionIndex ushr 8).toByte(), vote.actionIndex.toByte())
        val typed = mapOf("voterKind" to vote.voterKind, "voterHash" to vote.voterHash.toHexString(), "actionTxId" to vote.actionTransactionId.toHexString(), "actionIndex" to vote.actionIndex, "vote" to vote.vote, "anchor" to vote.anchor?.let(::cborValue))
        return key to typed
    }

    private fun proposalProjection(
        txBodyId: ByteArray,
        index: Int,
        proposal: DecodedProposal,
    ): Pair<ByteArray, Map<String, Any?>> {
        val key = txBodyId + byteArrayOf((index ushr 8).toByte(), index.toByte())
        val typed = mapOf("actionKind" to proposal.actionKind, "deposit" to proposal.deposit.toString(), "rewardAccount" to proposal.rewardAccount.toHexString(), "action" to cborValue(proposal.action), "anchor" to cborValue(proposal.anchor))
        return key to typed
    }

    private fun certificate(
        context: LedgerRepository.ProjectionContext,
        member: Long,
        position: Int,
        cert: DecodedCertificate,
        effective: Boolean
    ) {
        val (family, key, typed) = certificateProjection(cert)
        governance(context, member, position, "CERTIFICATE", key, cert.amount, cert.raw, typed, effective)
        if (!effective) return
        project(context.network, context.inclusion, member, family, key, json.writeValueAsString(typed), context.nextSequence++)
        if (cert.kind == 3) project(context.network, context.inclusion, member, "POOL_RETIREMENT", key, "null", context.nextSequence++)
    }

    private fun governance(
        context: LedgerRepository.ProjectionContext,
        member: Long,
        position: Int,
        kind: String,
        target: ByteArray?,
        amount: BigInteger?,
        raw: CborDataItem,
        typed: Any,
        effective: Boolean
    ) {
        if (context.isNewInclusion || CertificateGovernanceEffectsTable.selectAll().where { (CertificateGovernanceEffectsTable.member eq member) and (CertificateGovernanceEffectsTable.kind eq kind) and (CertificateGovernanceEffectsTable.position eq position) }.empty()) {
            CertificateGovernanceEffectsTable.insert {
                it[CertificateGovernanceEffectsTable.member] = member
                it[CertificateGovernanceEffectsTable.position] = position
                it[CertificateGovernanceEffectsTable.kind] = kind
                it[CertificateGovernanceEffectsTable.target] = target
                it[CertificateGovernanceEffectsTable.amount] = amount?.toBigDecimal()
                it[CertificateGovernanceEffectsTable.raw] = raw.rawBytes()
                it[CertificateGovernanceEffectsTable.typed] = json.writeValueAsString(typed)
                it[CertificateGovernanceEffectsTable.effective] = effective
            }
        }
    }

    private fun state(
        network: String,
        family: String,
        key: ByteArray
    ): ResultRow? =
        DerivedAccountGovernanceStatesTable
            .selectAll()
            .where {
                (DerivedAccountGovernanceStatesTable.network eq network) and (DerivedAccountGovernanceStatesTable.family eq family) and (DerivedAccountGovernanceStatesTable.key eq key)
            }.singleOrNull()

    private fun project(
        network: String,
        inclusion: Long,
        member: Long,
        family: String,
        key: ByteArray,
        value: String,
        sequence: Int
    ) {
        val prior = state(network, family, key)
        ReversibleChangesTable.insert {
            it[ReversibleChangesTable.inclusion] = inclusion
            it[ReversibleChangesTable.sequence] = sequence
            it[ReversibleChangesTable.family] = family
            it[ReversibleChangesTable.key] = key
            it[priorValue] = prior?.get(DerivedAccountGovernanceStatesTable.value)
            it[priorInclusion] = prior?.get(DerivedAccountGovernanceStatesTable.inclusion)
            it[priorMember] = prior?.get(DerivedAccountGovernanceStatesTable.member)
        }
        if (prior == null) {
            DerivedAccountGovernanceStatesTable.insert {
                it[DerivedAccountGovernanceStatesTable.network] = network
                it[DerivedAccountGovernanceStatesTable.family] = family
                it[DerivedAccountGovernanceStatesTable.key] = key
                it[DerivedAccountGovernanceStatesTable.value] = value
                it[DerivedAccountGovernanceStatesTable.inclusion] = inclusion
                it[DerivedAccountGovernanceStatesTable.member] = member
            }
        } else {
            DerivedAccountGovernanceStatesTable.update({ (DerivedAccountGovernanceStatesTable.network eq network) and (DerivedAccountGovernanceStatesTable.family eq family) and (DerivedAccountGovernanceStatesTable.key eq key) }) {
                it[DerivedAccountGovernanceStatesTable.value] = value
                it[DerivedAccountGovernanceStatesTable.inclusion] = inclusion
                it[DerivedAccountGovernanceStatesTable.member] = member
            }
        }
    }

    /** Flat typed nodes preserve structured keys without imposing a JSON/stack nesting limit on ledger data. */
    fun cborValue(root: CborDataItem): Any {
        val pending = ArrayList<CborDataItem>()
        val nodes = ArrayList<Map<String, Any?>>()
        pending.add(root)
        var index = 0
        while (index < pending.size) {
            val item = pending[index++]

            fun enqueue(children: List<CborDataItem>): List<Int> {
                val start = pending.size
                pending.addAll(children)
                return List(children.size) { start + it }
            }

            if (item.tag != null) {
                val tag = requireNotNull(CborTag.outermostTag(item)).toULong().toString()
                val childIndex = pending.size
                pending.add(CborTag.untag(item))
                nodes.add(mapOf("type" to "tag", "tag" to tag, "value" to childIndex))
            } else {
                nodes.add(
                    when (item) {
                        is CborInteger -> mapOf("type" to "integer", "value" to item.value.toString())
                        is CborByteString -> mapOf("type" to "bytes", "hex" to item.toByteArray().toHexString())
                        is CborTextString -> mapOf("type" to "text", "value" to item.value)
                        is CborArray -> mapOf("type" to "array", "items" to enqueue(item))
                        is CborMap -> {
                            val flatChildren = ArrayList<CborDataItem>(item.entryPairs.size * 2)
                            for ((k, v) in item.entryPairs) {
                                flatChildren.add(k)
                                flatChildren.add(v)
                            }
                            mapOf("type" to "map", "entries" to enqueue(flatChildren).chunked(2))
                        }
                        is CborSimpleValue ->
                            when {
                                item == CborSimpleValue.NULL -> mapOf("type" to "null")
                                item.booleanValueOrNull != null -> mapOf("type" to "boolean", "value" to item.booleanValue)
                                else -> mapOf("type" to "simple", "rawHex" to item.rawBytes().toHexString())
                            }
                        else -> mapOf("type" to "simple", "rawHex" to item.rawBytes().toHexString())
                    }
                )
            }
        }
        return mapOf("root" to 0, "nodes" to nodes)
    }
}
