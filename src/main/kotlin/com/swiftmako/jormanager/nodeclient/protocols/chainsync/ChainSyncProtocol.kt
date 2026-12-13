package com.swiftmako.jormanager.nodeclient.protocols.chainsync

import com.firehose.controllers.nodeclient.protocol.Agency
import com.google.iot.cbor.CborArray
import com.google.iot.cbor.CborReader
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.entities.ChainBlock
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.ktx.elementToLong
import com.swiftmako.jormanager.ktx.elementToHexString
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.pooltool.Data
import com.swiftmako.jormanager.model.pooltool.PooltoolStats
import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocol
import com.swiftmako.jormanager.nodeclient.protocols.NetworkChainSession
import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.nodeclient.protocols.mux.muxByteBufferPool
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.services.PooltoolService
import com.swiftmako.jormanager.utils.Blake2b
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.bouncycastle.crypto.digests.Blake2bDigest
import org.slf4j.LoggerFactory

class ChainSyncProtocol(
    private val host: Host,
    private val shelleyGenesisHash: ByteArray,
    private val chainBlocks: List<ChainBlock>,
    private val chainRepository: ChainRepository,
    private val isPooltool: Boolean,
    private val pooltoolService: PooltoolService,
    private val pooltoolApiKey: String,
    private val poolId: String,
    private val session: NetworkChainSession? = null,
    private val node: Node? = null,
    private val cardanoRepository: CardanoRepository? = null,
    private val intersectionPoints: List<ChainPoint> = emptyList(),
    private val maxInFlight: Int = MAX_IN_FLIGHT,
    private val persistChainHeaders: Boolean = true,
    private val headerOnly: Boolean = false,
    private val byronEpochSlots: Long? = null,
) : MiniProtocol(protocolId = 0x0002.toShort()),
    CoroutineScope {
    companion object {
        const val MAX_IN_FLIGHT = NetworkChainSession.MAX_BATCH_SIZE

        private val POOLTOOL_TIMESTAMP_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSX", Locale.ROOT).withZone(ZoneOffset.UTC)

        internal fun formatPooltoolTimestamp(epochMillis: Long): String = POOLTOOL_TIMESTAMP_FORMATTER.format(Instant.ofEpochMilli(epochMillis))
    }

    private sealed interface PendingUpdate {
        val holdsPermit: Boolean

        data class Forward(
            val era: Int,
            val msg: MsgRollForward,
            val tip: ChainPoint,
            val point: ChainPoint,
            override val holdsPermit: Boolean = true,
        ) : PendingUpdate

        class Control(
            override val holdsPermit: Boolean,
            val action: () -> Unit,
        ) : PendingUpdate
    }

    private class CachedTipEtaV(
        val blockNumber: Long,
        val hash: String,
        val etaV: ByteArray,
    )

    private val log by lazy { LoggerFactory.getLogger("ChainSyncProtocol") }
    private var nextLogTime = Long.MIN_VALUE

    private val job = SupervisorJob()
    override val coroutineContext: CoroutineContext =
        job + Dispatchers.IO +
            CoroutineExceptionHandler { _, throwable ->
                if (throwable !is CancellationException) {
                    log.error("Uncaught coroutine exception!", throwable)
                }
            }

    override val rxBufferSize: Int = 64 * 1024

    override val duplex: Boolean
        get() = (session != null || headerOnly) && !isPooltool

    @Volatile
    private var state = State.Idle
        set(value) {
            field = value
            _agencyFlow.tryEmit(agency)
        }

    private val pendingUpdates = ArrayDeque<PendingUpdate>()
    private var inFlight = 0
    private var awaitingReply = false
    private var pausedAtTip = false
    private var drainingRollback = false
    private val txWakeup = MutableStateFlow(0L)
    private var lastPersistedTip: Pair<Long, ChainPoint>? = null

    @Volatile
    private var cachedTipEtaV: CachedTipEtaV? = null

    @Volatile
    private var reconcileUntilBlockNumber: Long? = null
    private val stateLock = Any()

    private val _agencyFlow = MutableSharedFlow<Agency>(replay = 1, extraBufferCapacity = 4).apply { tryEmit(agency) }
    override val agencyFlow: Flow<Agency> = _agencyFlow

    override val agency: Agency
        get() =
            when (state) {
                State.Idle -> Agency.Client
                State.Done -> Agency.None
                else -> Agency.Server
            }

    override val canSend: Boolean
        get() =
            if (!duplex) {
                agency == Agency.Client
            } else {
                synchronized(stateLock) { canSendWireLocked() }
            }

    override val canReceive: Boolean
        get() =
            if (!duplex) {
                agency == Agency.Server
            } else {
                synchronized(stateLock) {
                    state == State.Intersect || state == State.CanAwait || state == State.MustReply
                }
            }

    private var isIntersectFound = false

    // hardcode for now
    private val lastByronBlocks: List<Pair<Long, ByteArray>> =
        listOf(
            // testing bad block with huge token value
            // Pair(18342080L, "9d9a97918b9b77bed4e72eabb43b64b34affc929846d528babcd1d2f90976c2f".hexToByteArray()),
            // testing bad block with null value
            // Pair(23428799L, "fae8158c9fb6f53389d55ecb80b0538fde879a0b56dffc04904eb6d3359de4e3".hexToByteArray()),
            // testing hanging
            // Pair(25530527L, "cd02dd5f4e7a3198e94261d0a49335a0e0442a7dde794a161be175053781eabb".hexToByteArray()),
            // Pair(25530581L, "d9a9004c29643ff43cfe217f0e59017be359c6b864e66e795c884c5d3a7bf470".hexToByteArray()),
            Pair(4492799L, "f8084c61b6a238acec985b59310b6ecec49c0ab8352249afd7268da5cff2a457".hexToByteArray()), // mainnet
            Pair(84242L, "45899e8002b27df291e09188bfe3aeb5397ac03546a7d0ead93aa2500860f1af".hexToByteArray()), // preprod
            Pair(719L, "e5400faf19e712ebc5ff5b4b44cecb2b140d1cca25a011e36a91d89e97f53e2e".hexToByteArray()), // guild
        )

    private val blockSaveFlow = MutableSharedFlow<MsgRollForward>()
    private val eras = Channel<Int>(Channel.CONFLATED)
    private var lastObservedEra: Int? = null

    private val chainBlocksPairs by lazy {
        chainBlocks.map { chainBlock ->
            Pair(
                chainBlock.slotNumber,
                chainBlock.hash.hexToByteArray()
            )
        }
    }

    private var _tipToIntersect: List<Pair<Long, ByteArray>>? = null
    val tipToIntersect: List<Pair<Long, ByteArray>>
        get() = _tipToIntersect ?: chainBlocksPairs

    init {
        require(maxInFlight in 1..NetworkChainSession.MAX_BATCH_SIZE) { "Invalid maxInFlight $maxInFlight" }
        initBlockReceiveHandler()
        if (session != null && node != null && cardanoRepository != null) {
            launch {
                for (era in eras) {
                    try {
                        cardanoRepository.observeBlockEra(host, node, era)
                    } catch (e: Exception) {
                        log.warn("Current-era refresh failed for node ${node.id}", e)
                    }
                }
            }
        }
    }

    private fun canSendWireLocked(): Boolean {
        if (state == State.Done || state == State.Intersect) return false
        if (!isIntersectFound) return true
        return !awaitingReply && !drainingRollback && inFlight < maxInFlight && (!pausedAtTip || inFlight == 0)
    }

    private fun refreshDuplexStateLocked() {
        if (state == State.Done || state == State.Intersect) return
        state =
            when {
                inFlight == 0 -> State.Idle
                awaitingReply -> State.MustReply
                else -> State.CanAwait
            }
    }

    private suspend fun drainPendingUpdates() {
        while (true) {
            currentCoroutineContext().ensureActive()
            var control: PendingUpdate.Control? = null
            var forwards: List<PendingUpdate.Forward>? = null
            synchronized(stateLock) {
                if (state == State.Done || pendingUpdates.isEmpty()) return
                when (val first = pendingUpdates.removeFirst()) {
                    is PendingUpdate.Control -> control = first
                    is PendingUpdate.Forward -> {
                        val batch = ArrayList<PendingUpdate.Forward>(pendingUpdates.size + 1)
                        batch.add(first)
                        while (pendingUpdates.firstOrNull() is PendingUpdate.Forward) {
                            batch.add(pendingUpdates.removeFirst() as PendingUpdate.Forward)
                        }
                        forwards = batch
                    }
                }
            }
            if (control != null) {
                control.action.invoke()
            } else if (forwards != null) {
                drainForwardBatch(forwards)
            }
        }
    }

    private suspend fun drainForwardBatch(forwards: List<PendingUpdate.Forward>) {
        val active = session
        if (active == null) {
            if (synchronized(stateLock) { state == State.Done }) return
            val nonByron = forwards.mapNotNull { if (it.era != 0) it.msg else null }
            if (nonByron.isNotEmpty()) {
                saveHeaderRuns(nonByron)
            }
            return
        }
        var handedOff = false
        try {
            if (synchronized(stateLock) { state == State.Done }) return
            for (item in forwards) {
                if (lastObservedEra != item.era) {
                    lastObservedEra = item.era
                    eras.trySend(item.era)
                }
                observeTip(active, item.tip, force = false)
                active.tipBlockNumber = item.msg.chainTip.block
            }
            if (active.defaultNetwork && persistChainHeaders) {
                val nonByron = forwards.mapNotNull { if (it.era != 0) it.msg else null }
                if (nonByron.isNotEmpty()) {
                    saveHeaderRuns(nonByron)
                }
            }
            currentCoroutineContext().ensureActive()
            val points = forwards.map { it.point }
            synchronized(stateLock) {
                if (state != State.Done) {
                    active.enqueueAll(points)
                    handedOff = true
                }
            }
        } finally {
            if (!handedOff) {
                repeat(forwards.size) { active.release() }
            }
        }
    }

    override suspend fun awaitCanSend(): Boolean {
        if (!duplex) return false
        while (true) {
            currentCoroutineContext().ensureActive()
            drainPendingUpdates()
            currentCoroutineContext().ensureActive()
            val decision =
                synchronized(stateLock) {
                    when {
                        state == State.Done -> false
                        pendingUpdates.isNotEmpty() -> null
                        canSendWireLocked() -> true
                        else -> null
                    }
                }
            if (decision != null) return decision
            val shouldWait =
                synchronized(stateLock) {
                    state != State.Done && pendingUpdates.isEmpty() && !canSendWireLocked()
                }
            if (shouldWait) {
                txWakeup.first {
                    synchronized(stateLock) {
                        state == State.Done || pendingUpdates.isNotEmpty() || canSendWireLocked()
                    }
                }
            }
        }
    }

    override fun shutdown() {
        var permitsToRelease = 0
        synchronized(stateLock) {
            state = State.Done
            permitsToRelease = inFlight + pendingUpdates.count { it.holdsPermit }
            inFlight = 0
            awaitingReply = false
            pausedAtTip = false
            drainingRollback = false
            pendingUpdates.clear()
            txWakeup.value++
        }
        if (session != null) {
            repeat(permitsToRelease) { session.release() }
        }
        eras.close()
        job.cancelChildren()
    }

    override suspend fun sendDataOrNull(): ByteBuffer? = sendDataInternal(allowNullOnPause = true)

    override suspend fun sendData(): ByteBuffer =
        sendDataInternal(allowNullOnPause = false)
            ?: throw IllegalStateException("We should not call sendData() when we're in a $state state!")

    private suspend fun sendDataInternal(allowNullOnPause: Boolean): ByteBuffer? {
        currentCoroutineContext().ensureActive()
        drainPendingUpdates()
        currentCoroutineContext().ensureActive()

        if (!duplex) {
            val needsPermit = isIntersectFound && session != null
            var reserved = false
            try {
                if (needsPermit) {
                    val active = requireNotNull(session)
                    reserved = active.tryReserve()
                    if (!reserved) {
                        drainPendingUpdates()
                        currentCoroutineContext().ensureActive()
                        active.reserve()
                        reserved = true
                    }
                }
                currentCoroutineContext().ensureActive()
                synchronized(stateLock) {
                    check(state == State.Idle) { "We should not call sendData() when we're in a $state state!" }
                    val payload = muxByteBufferPool.borrow()
                    state =
                        if (isIntersectFound) {
                            log.trace("MsgRequestNext")
                            MsgRequestNext().writeToBuffer(payload)
                            State.CanAwait
                        } else {
                            log.trace("MsgFindIntersect")
                            if (tipToIntersect.isNotEmpty()) {
                                MsgFindIntersect(tipToIntersect).writeToBuffer(payload)
                            } else {
                                MsgFindIntersect(lastByronBlocks).writeToBuffer(payload)
                            }
                            _tipToIntersect = null
                            State.Intersect
                        }
                    return payload.flip()
                }
            } catch (e: Throwable) {
                if (reserved) requireNotNull(session).release()
                throw e
            }
        }

        val intersectPayload =
            synchronized(stateLock) {
                if (state == State.Done) {
                    if (allowNullOnPause) return null
                    error("We should not call sendData() when we're in a $state state!")
                }
                if (!isIntersectFound) {
                    check(state == State.Idle) { "We should not call sendData() when we're in a $state state!" }
                    val payload = muxByteBufferPool.borrow()
                    try {
                        log.trace("MsgFindIntersect")
                        val intersectPairs =
                            if (headerOnly) {
                                tipToIntersect.ifEmpty { lastByronBlocks }
                            } else {
                                intersectionPoints.map { it.slot.toLong() to it.hash.hexToByteArray() }
                            }
                        MsgFindIntersect(
                            intersectPairs,
                            includeOrigin = true,
                        ).writeToBuffer(payload)
                        _tipToIntersect = null
                        state = State.Intersect
                        txWakeup.value++
                        payload.flip()
                    } catch (e: Throwable) {
                        muxByteBufferPool.recycle(payload)
                        throw e
                    }
                } else {
                    if (!canSendWireLocked()) {
                        if (allowNullOnPause) return null
                        error("We should not call sendData() when we're in a $state state!")
                    }
                    null
                }
            }
        if (intersectPayload != null) return intersectPayload

        val active = session
        if (active != null && !reservePermit(active, allowNullOnPause)) return null
        var committed = false
        try {
            drainPendingUpdates()
            currentCoroutineContext().ensureActive()
            synchronized(stateLock) {
                if (state == State.Done || !canSendWireLocked()) {
                    if (allowNullOnPause) return null
                    error("We should not call sendData() when we're in a $state state!")
                }
                val payload = muxByteBufferPool.borrow()
                try {
                    log.trace("MsgRequestNext")
                    MsgRequestNext().writeToBuffer(payload)
                    inFlight++
                    refreshDuplexStateLocked()
                    txWakeup.value++
                    committed = true
                    return payload.flip()
                } catch (e: Throwable) {
                    muxByteBufferPool.recycle(payload)
                    throw e
                }
            }
        } finally {
            if (!committed && active != null) active.release()
        }
    }

    private suspend fun reservePermit(
        active: NetworkChainSession,
        allowNullOnPause: Boolean,
    ): Boolean {
        while (true) {
            if (active.tryReserve()) return true
            drainPendingUpdates()
            currentCoroutineContext().ensureActive()
            synchronized(stateLock) {
                if (state == State.Done || !canSendWireLocked()) {
                    if (allowNullOnPause) return false
                    error("We should not call sendData() when we're in a $state state!")
                }
            }
            if (active.tryReserve()) return true
            val gotPermit = AtomicBoolean(false)
            try {
                coroutineScope {
                    val reserveJob =
                        launch {
                            active.reserve()
                            gotPermit.set(true)
                        }
                    val wakeJob =
                        launch {
                            txWakeup.first {
                                synchronized(stateLock) {
                                    state == State.Done || pendingUpdates.isNotEmpty() || !canSendWireLocked()
                                }
                            }
                            reserveJob.cancel()
                        }
                    reserveJob.join()
                    wakeJob.cancelAndJoin()
                }
            } catch (e: Throwable) {
                if (gotPermit.get()) active.release()
                throw e
            }
            if (gotPermit.get()) return true
        }
    }

    override fun receiveData(payload: ByteBuffer) {
        val currentState = synchronized(stateLock) { state }
        when (currentState) {
            State.Done -> return

            State.CanAwait, State.MustReply -> {
                ByteArrayInputStream(payload.array(), payload.position(), payload.remaining()).use { byteStream ->
                    CborReader.createFromInputStream(byteStream).apply {
                        while (byteStream.available() > 0) {
                            val cborArray =
                                try {
                                    readDataItem() as CborArray
                                } catch (e: Throwable) {
                                    log.error("Error parsing cbor (position: ${payload.position()}, limit: ${payload.limit()}, remaining: ${payload.remaining()}: ${payload.array()}")
                                    throw e
                                }
                            val messageId: Long = cborArray.elementToLong(0)
                            when (messageId) {
                                MsgRollForward.MESSAGE_ID -> {
                                    if (log.isTraceEnabled) {
                                        log.trace("MsgRollForward: ${cborArray.toCborByteArray().toHexString()}")
                                    }
                                    val era = (cborArray.elementAt(1) as CborArray).elementToLong(0).toInt()
                                    val msgRollForward =
                                        MsgRollForwardAdapter
                                            .fromCborArray(cborArray, session?.byronEpochSlots ?: byronEpochSlots)
                                            .orElseThrow {
                                                IllegalStateException("Unable to decode era $era chain header")
                                            }
                                    if (isPooltool) {
                                        val isTip = msgRollForward.chainTip.hash == msgRollForward.hash
                                        if (isTip) {
                                            runBlocking {
                                                blockSaveFlow.emit(msgRollForward)
                                            }
                                        } else {
                                            _tipToIntersect = listOf(
                                                Pair(
                                                    msgRollForward.chainTip.slot,
                                                    msgRollForward.chainTip.hash.hexToByteArray()
                                                )
                                            ) + chainBlocksPairs
                                            isIntersectFound = false
                                        }
                                        synchronized(stateLock) {
                                            awaitingReply = false
                                            state = State.Idle
                                        }
                                    } else {
                                        check(session != null || headerOnly) { "ChainSync session unavailable" }
                                        val tip = ChainPoint(msgRollForward.chainTip.slot.toString(), msgRollForward.chainTip.hash)
                                        val point = ChainPoint(msgRollForward.slotNumber.toString(), msgRollForward.hash)
                                        val atTip = msgRollForward.chainTip.hash == msgRollForward.hash || msgRollForward.blockNumber >= msgRollForward.chainTip.block
                                        enqueueReplyUpdate(
                                            atTip = atTip,
                                            isRollback = false,
                                            update = PendingUpdate.Forward(era = era, msg = msgRollForward, tip = tip, point = point, holdsPermit = session != null),
                                        )
                                    }
                                }

                                MsgRollBackward.MESSAGE_ID -> {
                                    log.info("MsgRollBackward: ${cborArray.toCborByteArray().toHexString()}")
                                    if (session != null) {
                                        val active = session
                                        val point = parsePoint(cborArray.elementAt(1) as CborArray)
                                        val tip = cborArray.elementAt(2) as CborArray
                                        val tipHeight = tip.elementToLong(1)
                                        val tipPoint = parsePoint(tip.elementAt(0) as CborArray)
                                        enqueueReplyUpdate(
                                            atTip = point == tipPoint,
                                            isRollback = true,
                                            update =
                                                PendingUpdate.Control(holdsPermit = true) {
                                                    try {
                                                        if (synchronized(stateLock) { state == State.Done }) return@Control
                                                        active.rollback(point)
                                                        if (active.defaultNetwork && persistChainHeaders) {
                                                            cachedTipEtaV = null
                                                            reconcileUntilBlockNumber = null
                                                            chainRepository.rollbackHeaders(point)
                                                        }
                                                        active.tipBlockNumber = tipHeight
                                                        observeTip(active, tipPoint, force = true)
                                                    } finally {
                                                        active.release()
                                                    }
                                                },
                                        )
                                    } else if (headerOnly) {
                                        val point = parsePoint(cborArray.elementAt(1) as CborArray)
                                        val tip = cborArray.elementAt(2) as CborArray
                                        val tipPoint = parsePoint(tip.elementAt(0) as CborArray)
                                        enqueueReplyUpdate(
                                            atTip = point == tipPoint,
                                            isRollback = true,
                                            update =
                                                PendingUpdate.Control(holdsPermit = false) {
                                                    if (synchronized(stateLock) { state == State.Done }) return@Control
                                                    cachedTipEtaV = null
                                                    reconcileUntilBlockNumber = null
                                                    chainRepository.rollbackHeaders(point)
                                                },
                                        )
                                    } else {
                                        synchronized(stateLock) {
                                            awaitingReply = false
                                            state = State.Idle
                                        }
                                    }
                                }

                                MsgAwaitReply.MESSAGE_ID -> {
                                    log.trace("MsgAwaitReply: ${cborArray.toCborByteArray().toHexString()}")
                                    synchronized(stateLock) {
                                        if (state == State.Done) return
                                        check(state == State.CanAwait && !awaitingReply) { "Unexpected MsgAwaitReply in $state" }
                                        awaitingReply = true
                                        pausedAtTip = true
                                        state = State.MustReply
                                        txWakeup.value++
                                    }
                                }
                                else -> throw IllegalStateException("Unexpected chain sync message $messageId in $state")
                            }
                        }
                    }
                }
            }

            State.Intersect -> {
                ByteArrayInputStream(payload.array(), payload.position(), payload.remaining()).use { byteStream ->
                    CborReader.createFromInputStream(byteStream).apply {
                        while (byteStream.available() > 0) {
                            val cborArray = readDataItem() as CborArray
                            val messageId: Long = cborArray.elementToLong(0)
                            when (messageId) {
                                MsgIntersectFound.MESSAGE_ID -> {
                                    log.info("MsgIntersectFound: ${cborArray.toCborByteArray().toHexString()}")
                                    if (session != null) {
                                        val active = session
                                        val point = parsePoint(cborArray.elementAt(1) as CborArray)
                                        val tip = cborArray.elementAt(2) as CborArray
                                        val tipHeight = tip.elementToLong(1)
                                        val tipPoint = parsePoint(tip.elementAt(0) as CborArray)
                                        synchronized(stateLock) {
                                            if (state == State.Done) return
                                            check(state == State.Intersect && inFlight == 0) { "Unexpected chain sync response in $state" }
                                            isIntersectFound = true
                                            pendingUpdates.addLast(
                                                PendingUpdate.Control(holdsPermit = false) {
                                                    if (synchronized(stateLock) { state == State.Done }) return@Control
                                                    if (active.defaultNetwork && persistChainHeaders) {
                                                        cachedTipEtaV = null
                                                        reconcileUntilBlockNumber = null
                                                    }
                                                    if (point != intersectionPoints.firstOrNull()) {
                                                        active.rollback(point)
                                                        if (active.defaultNetwork && persistChainHeaders) chainRepository.rollbackHeaders(point)
                                                    }
                                                    active.tipBlockNumber = tipHeight
                                                    observeTip(active, tipPoint, force = true)
                                                }
                                            )
                                            state = State.Idle
                                            txWakeup.value++
                                        }
                                    } else if (headerOnly) {
                                        val point = parsePoint(cborArray.elementAt(1) as CborArray)
                                        val firstKnown = chainBlocks.firstOrNull()?.let { ChainPoint(it.slotNumber.toString(), it.hash) }
                                        synchronized(stateLock) {
                                            if (state == State.Done) return
                                            check(state == State.Intersect && inFlight == 0) { "Unexpected chain sync response in $state" }
                                            isIntersectFound = true
                                            pendingUpdates.addLast(
                                                PendingUpdate.Control(holdsPermit = false) {
                                                    if (synchronized(stateLock) { state == State.Done }) return@Control
                                                    cachedTipEtaV = null
                                                    reconcileUntilBlockNumber = null
                                                    if (point != null && firstKnown != null && point != firstKnown) {
                                                        chainRepository.rollbackHeaders(point)
                                                    }
                                                }
                                            )
                                            state = State.Idle
                                            txWakeup.value++
                                        }
                                    } else {
                                        isIntersectFound = true
                                        state = State.Idle
                                    }
                                }

                                MsgIntersectNotFound.MESSAGE_ID -> {
                                    log.info("MsgIntersectNotFound: ${cborArray.toCborByteArray().toHexString()}")
                                    if (session != null || headerOnly) throw IllegalStateException("No chain intersection, including origin")
                                    isIntersectFound = tipToIntersect.isEmpty()
                                    state = State.Idle
                                }
                                else -> throw IllegalStateException("Unexpected chain sync message $messageId in $state")
                            }
                        }
                    }
                }
            }

            else -> throw IllegalStateException("We should not call receiveData() when we're not in a $currentState state!")
        }
    }

    private fun enqueueReplyUpdate(
        atTip: Boolean,
        isRollback: Boolean,
        update: PendingUpdate,
    ) {
        synchronized(stateLock) {
            if (state == State.Done) return
            check((state == State.CanAwait || state == State.MustReply) && inFlight > 0) {
                "Unexpected chain sync response in $state"
            }
            inFlight--
            awaitingReply = false
            if (isRollback) {
                drainingRollback = inFlight > 0
            } else if (inFlight == 0) {
                drainingRollback = false
            }
            if (!atTip) {
                pausedAtTip = false
            }
            pendingUpdates.addLast(update)
            refreshDuplexStateLocked()
            txWakeup.value++
        }
    }

    private fun observeTip(
        active: NetworkChainSession,
        point: ChainPoint?,
        force: Boolean
    ) {
        if (point == null) {
            lastPersistedTip = null
            return
        }
        val key = active.generation to point
        if (force || lastPersistedTip != key) {
            active.coordinator.observeTip(active.networkKey, point, key.first)
            lastPersistedTip = key
        }
    }

    private fun parsePoint(point: CborArray): ChainPoint? = if (point.size() == 0) null else ChainPoint(point.elementToLong(0).toString(), point.elementToHexString(1))

    private fun saveHeaderRuns(headers: List<MsgRollForward>) {
        var start = 0
        while (start < headers.size) {
            var end = start + 1
            while (
                end < headers.size &&
                headers[end].blockNumber == headers[end - 1].blockNumber + 1 &&
                (headers[end].prevHash.isEmpty() || headers[end].prevHash == headers[end - 1].hash)
            ) {
                end++
            }
            saveContiguousHeaders(headers.subList(start, end))
            start = end
        }
    }

    private fun saveContiguousHeaders(run: List<MsgRollForward>) {
        if (synchronized(stateLock) { state == State.Done }) return
        val first = run.first()
        val cached = cachedTipEtaV
        val contiguousWithCache =
            cached != null &&
                cached.blockNumber == first.blockNumber - 1 &&
                (first.prevHash.isEmpty() || first.prevHash == cached.hash)
        val highWaterMark = reconcileUntilBlockNumber
        val reconcile = !contiguousWithCache || (highWaterMark != null && first.blockNumber <= highWaterMark)
        var rollingPrevious =
            if (contiguousWithCache) {
                cached.etaV
            } else {
                chainRepository
                    .findEtaVByBlockNumber(first.blockNumber - 1)
                    ?.takeIf { it.isNotEmpty() }
                    ?.hexToByteArray()
                    ?: shelleyGenesisHash
            }
        val blocksToSave = ArrayList<ChainBlock>(run.size)
        for (msg in run) {
            val eta = Blake2b.hash256(msg.etaVrf.hexToByteArray())
            val nextEtaV = Blake2b.hash256(rollingPrevious, eta)
            rollingPrevious = nextEtaV
            blocksToSave.add(
                ChainBlock(
                    blockNumber = msg.blockNumber,
                    slotNumber = msg.slotNumber,
                    hash = msg.hash,
                    prevHash = msg.prevHash,
                    etaV = nextEtaV.toHexString(),
                    poolId = nodeVKeyToPoolId(msg.nodeVKey),
                    leaderVrf = msg.leaderVrf,
                ),
            )
        }
        val remainingMax = chainRepository.saveHeaderBatch(blocksToSave, reconcile = reconcile)
        reconcileUntilBlockNumber = if (reconcile) remainingMax else null
        val last = run.last()
        cachedTipEtaV = CachedTipEtaV(last.blockNumber, last.hash, rollingPrevious)
        for (index in run.indices) {
            logSavedBlock(run[index], blocksToSave[index].poolId)
        }
    }

    internal fun logSavedBlock(
        msg: MsgRollForward,
        producer: String,
        now: Long = System.nanoTime()
    ) {
        if (!log.isInfoEnabled) return
        val periodic = now >= nextLogTime
        val isTip = msg.hash == msg.chainTip.hash || msg.blockNumber >= msg.chainTip.block
        if (!periodic && !isTip) return
        if (periodic) nextLogTime = now + 10_000_000_000L
        val tip = maxOf(msg.blockNumber, msg.chainTip.block)
        val percent = if (tip == 0L) 100.0 else floor(msg.blockNumber.toDouble() / tip * 10000.0) / 100.0
        log.info("ChainSync: Saved block: ${msg.blockNumber} of $tip, %.2f%% synced, poolId: ${producer.take(9)}...".format(Locale.ROOT, percent))
    }

    private fun initBlockReceiveHandler() {
        launch(start = CoroutineStart.UNDISPATCHED) { blockSaveFlow.collect { sendBlockToPooltool(it) } }
    }

    private var lastNodeVersionTime = 0L
    private var nodeVersion = ""

    private suspend fun sendBlockToPooltool(msgRollForward: MsgRollForward) {
        val now = System.currentTimeMillis()
        if (now - lastNodeVersionTime > 3600L) {
            val hostConnection = HostConnection(host)
            val versionString = hostConnection.command("${host.cardanoNodePath} --version").trim()
            Regex("cardano-node (\\d+\\.\\d+\\.\\d+) .*\ngit rev ([a-f0-9]{5}).*")
                .matchEntire(versionString)
                ?.let { matchResult ->
                    nodeVersion = "${matchResult.groupValues[1]}:${matchResult.groupValues[2]}"
                }
            lastNodeVersionTime = now
        }
        try {
            val at = formatPooltoolTimestamp(now)
            val stats =
                PooltoolStats(
                    apiKey = pooltoolApiKey,
                    poolId = poolId,
                    data =
                        Data(
                            nodeId = "", // future use
                            version = nodeVersion,
                            at = at, // 2020-12-12T23:47:04.112Z
                            blockNo = msgRollForward.blockNumber,
                            slotNo = msgRollForward.slotNumber,
                            blockHash = msgRollForward.hash,
                            parentHash = msgRollForward.prevHash,
                            leaderVrf = msgRollForward.leaderVrf,
                            blockVrf = msgRollForward.blockVrf,
                            blockVrfProof = msgRollForward.blockVrfProof,
                            nodeVKey = msgRollForward.nodeVKey,
                        )
                )
            log.info("Pooltool Request: $stats")
            val response = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { pooltoolService.sendStats(stats) }
            log.debug("pooltool response: {}", response.body)
        } catch (e: Throwable) {
            log.error("Error sending stats to pooltool!", e)
        }
    }

    private val blake2b224 = Blake2bDigest(224)

    private fun nodeVKeyToPoolId(nodeVKey: String): String {
        blake2b224.reset()
        val vKeyByteArray = nodeVKey.hexToByteArray()
        blake2b224.update(vKeyByteArray, 0, vKeyByteArray.size)
        val output = ByteArray(28)
        blake2b224.doFinal(output, 0)
        return output.toHexString()
    }

    enum class State {
        Idle,
        Intersect,
        CanAwait,
        MustReply,
        Done
    }
}
