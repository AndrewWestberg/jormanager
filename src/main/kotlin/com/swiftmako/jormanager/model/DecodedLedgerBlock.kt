package com.swiftmako.jormanager.model

import com.swiftmako.jormanager.utils.hash256
import java.math.BigInteger
import technology.westberg.kotlinx.cbor.model.CborDataItem

/** Decoded CBOR items retain their wire slices; callers must not mutate the input bytes. */
data class DecodedLedgerBlock(
    val header: CborDataItem,
    val body: CborDataItem,
    val transactions: List<DecodedTransactionBatch>,
    val leiosCertificate: CborDataItem?,
    val perasCertificate: CborDataItem?,
    val headerDetails: DecodedDijkstraHeader? = null,
    val byronHeader: DecodedByronHeader? = null,
    val encoded: ByteArray,
)

data class DecodedTransactionBatch(
    val raw: CborDataItem,
    val parent: DecodedTransactionMember,
    val children: List<DecodedTransactionMember>,
    /** Null denotes submission, not a producer-confirmed success. */
    val isValid: Boolean?
) {
    /** Pending transactions have no adopted effects. */
    val ordinaryEffectsApplied: Boolean get() = isValid == true
    val collateralEffectsApplied: Boolean get() = isValid == false
}

data class DecodedTransactionMember(
    val bodyId: ByteArray,
    val body: CborDataItem,
    val witnesses: CborDataItem,
    /** Null means absent; a CBOR null item records an explicitly present null. */
    val auxiliaryData: CborDataItem?,
    val inputs: List<DecodedInput>,
    val outputs: List<DecodedOutput>,
    val collateralInputs: List<DecodedInput>,
    val referenceInputs: List<DecodedInput>,
    val collateralReturn: DecodedOutput?,
    val fee: BigInteger?,
    val totalCollateral: BigInteger?,
    val withdrawals: List<DecodedAccountAmount>,
    val directDeposits: List<DecodedAccountAmount>,
    val accountIntervals: List<DecodedAccountInterval>,
    val startingAccountIntervals: List<DecodedAccountInterval>,
    val mint: List<DecodedAsset>,
    val witnessData: DecodedWitnessData,
    val auxiliary: DecodedAuxiliaryData?,
    val fields: Map<Int, CborDataItem>,
    val certificates: List<DecodedCertificate> = emptyList(),
    val votes: List<DecodedVote> = emptyList(),
    val proposals: List<DecodedProposal> = emptyList(),
    val guards: List<DecodedCredential> = emptyList(),
    val requiredGuards: List<DecodedRequiredGuard> = emptyList()
)

data class DecodedInput(
    val transactionId: ByteArray,
    val index: Int
)

data class DecodedAsset(
    val policy: ByteArray,
    val name: ByteArray,
    val quantity: BigInteger
)

data class DecodedOutput(
    val raw: CborDataItem,
    val address: ByteArray,
    val coin: BigInteger,
    val assets: List<DecodedAsset>,
    val datum: CborDataItem?,
    val referenceScript: CborDataItem?,
    val datumKind: Int? = null,
    val referenceScriptDetails: DecodedScript? = null
)

data class DecodedAccountAmount(
    val address: ByteArray,
    val amount: BigInteger
)

data class DecodedAccountInterval(
    val address: ByteArray,
    val lowerInclusive: BigInteger?,
    val upperExclusive: BigInteger?,
    val exact: BigInteger?
)

data class DecodedScript(
    val language: Int,
    val raw: CborDataItem
)

data class DecodedRedeemer(
    val purpose: Int,
    val index: BigInteger,
    val data: CborDataItem,
    val memory: BigInteger,
    val steps: BigInteger
)

data class DecodedWitnessData(
    val scripts: List<DecodedScript>,
    val datums: List<CborDataItem>,
    val redeemers: List<DecodedRedeemer>
)

data class DecodedAuxiliaryData(
    val metadata: CborDataItem?,
    val scripts: List<DecodedScript>
)

data class DecodedDijkstraHeader(
    val body: CborDataItem,
    val blockNumber: BigInteger,
    val slot: BigInteger,
    val previousHash: ByteArray?,
    val bodySize: BigInteger,
    val bodyHash: ByteArray,
    val highestSupportedMajor: BigInteger,
    val softwareTag: BigInteger,
    val containsLeiosCertificate: Boolean,
    val announcement: DecodedEbAnnouncement?,
    val issuerVkey: ByteArray,
    val vrfVkey: ByteArray,
    val vrfResult: ByteArray,
    val vrfProof: ByteArray,
    val headerHash: ByteArray = body.hash256(),
)

data class DecodedEbAnnouncement(
    val hash: ByteArray,
    val size: BigInteger
)

data class DecodedCredential(
    val kind: Int,
    val hash: ByteArray
)

data class DecodedPoolParameters(
    val operator: ByteArray,
    val vrf: ByteArray,
    val blsPublicKey: ByteArray?,
    val blsProof: ByteArray?,
    val pledge: BigInteger,
    val cost: BigInteger,
    val marginNumerator: BigInteger,
    val marginDenominator: BigInteger,
    val rewardAccount: ByteArray,
    val owners: List<ByteArray>,
    val relays: CborDataItem,
    val metadata: CborDataItem?
)

data class DecodedCertificate(
    val raw: CborDataItem,
    val kind: Int,
    val credential: DecodedCredential? = null,
    val pool: ByteArray? = null,
    val amount: BigInteger? = null,
    val epoch: BigInteger? = null,
    val poolParameters: DecodedPoolParameters? = null,
    val delegateRepresentative: CborDataItem? = null,
    val otherCredential: DecodedCredential? = null,
    val anchor: CborDataItem? = null
)

data class DecodedVote(
    val voterKind: Int,
    val voterHash: ByteArray,
    val actionTransactionId: ByteArray,
    val actionIndex: Int,
    val vote: Int,
    val anchor: CborDataItem?
)

data class DecodedProposal(
    val raw: CborDataItem,
    val deposit: BigInteger,
    val rewardAccount: ByteArray,
    val actionKind: Int,
    val action: CborDataItem,
    val anchor: CborDataItem,
    val previousAction: DecodedGovernanceActionId? = null,
    val treasuryWithdrawals: List<DecodedAccountAmount> = emptyList(),
    val guardrailHash: ByteArray? = null,
    val committeeRemoved: List<DecodedCredential> = emptyList(),
    val committeeAdded: List<DecodedCommitteeMember> = emptyList(),
    val quorumNumerator: BigInteger? = null,
    val quorumDenominator: BigInteger? = null,
    val parameters: CborDataItem? = null,
    val constitution: CborDataItem? = null,
    val protocolMajor: BigInteger? = null,
    val protocolMinor: BigInteger? = null
)

data class DecodedByronHeader(
    val boundary: Boolean,
    val headerHash: ByteArray,
    val previousHash: ByteArray,
    val blockNumber: BigInteger,
    val slot: BigInteger
)

data class DecodedRequiredGuard(
    val credential: DecodedCredential,
    val datum: CborDataItem?
)

data class DecodedGovernanceActionId(
    val transactionId: ByteArray,
    val index: Int
)

data class DecodedCommitteeMember(
    val credential: DecodedCredential,
    val epoch: BigInteger
)
