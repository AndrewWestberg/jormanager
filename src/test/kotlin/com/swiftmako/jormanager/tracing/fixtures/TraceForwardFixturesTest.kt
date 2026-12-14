package com.swiftmako.jormanager.tracing.fixtures

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.tracing.NodeStateDataPointDecoder
import com.swiftmako.jormanager.utils.JormanagerCbor
import org.json.JSONObject
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString

class TraceForwardFixturesTest {
    @Test
    fun msgDataPointsRequestBuildsExpectedCborShape() {
        val payload = TraceForwardFixtures.msgDataPointsRequest()
        val pinnedPayload = TraceForwardFixtures.pinnedNodeStateRequest()
        val request = payload.readSingleCborArray()
        val names = request[1] as CborArray

        assertThat(payload.toHex()).isEqualTo(pinnedPayload.toHex())
        assertThat(request.size).isEqualTo(2)
        assertThat(request[0].toDiagnosticString()).isEqualTo("1")
        assertThat(names.size).isEqualTo(NodeStateDataPointDecoder.REQUESTED_NAMES.size)
        assertThat(List(names.size) { index -> names[index].toDiagnosticString().trim('"') })
            .containsExactlyElementsIn(NodeStateDataPointDecoder.REQUESTED_NAMES)
            .inOrder()
        assertThat(List(names.size) { index -> names[index].toDiagnosticString().trim('"') })
            .contains(NodeStateDataPointDecoder.KEY_NODE_STARTUP_INFO)
    }

    @Test
    fun msgTraceObjectsRequestBuildsExpectedCborShape() {
        val payload = TraceForwardFixtures.msgTraceObjectsRequest(blocking = true, count = 25)
        val request = payload.readSingleCborArray()

        assertThat(payload.toHex()).isEqualTo("8301f582001819")
        assertThat(request.size).isEqualTo(3)
        assertThat(request[0].toDiagnosticString()).isEqualTo("1")
        assertThat(request[1].toDiagnosticString()).isEqualTo("true")
        assertThat((request[2] as CborArray)[0].toDiagnosticString()).isEqualTo("0")
        assertThat((request[2] as CborArray)[1].toDiagnosticString()).isEqualTo("25")
    }

    @Test
    fun msgTraceObjectsReplyEmptyBuildsExpectedCborShape() {
        val payload = TraceForwardFixtures.msgTraceObjectsReplyEmpty()
        val reply = payload.readSingleCborArray()

        assertThat(payload.toHex()).isEqualTo("820380")
        assertThat(reply.size).isEqualTo(2)
        assertThat(reply[0].toDiagnosticString()).isEqualTo("3")
        assertThat((reply[1] as CborArray).size).isEqualTo(0)
    }

    @Test
    fun msgTraceObjectsReplyBuildsNonEmptyCborShape() {
        val payload = TraceForwardFixtures.msgTraceObjectsReply(TraceForwardFixtures.adoptedBlockTraceObject())
        val reply = payload.readSingleCborArray()
        val traceObjects = reply[1] as CborArray

        assertThat(reply.size).isEqualTo(2)
        assertThat(reply[0].toDiagnosticString()).isEqualTo("3")
        assertThat(traceObjects.size).isEqualTo(1)
        assertThat(traceObjects[0].toDiagnosticString()).contains("\\\"ns\\\"")
        assertThat(traceObjects[0].toDiagnosticString()).contains("Forge.Loop.AdoptedBlock")
    }

    @Test
    fun msgDataPointsReplyBuildsPinnedNodeStateShape() {
        val payload = TraceForwardFixtures.msgDataPointsReply(*TraceForwardFixtures.fullNodeStateDataPoints().toTypedArray())
        val pinnedPayload = TraceForwardFixtures.pinnedNodeStateReply()
        val reply = payload.readSingleCborArray()
        val dataPoints = reply[1] as CborArray
        val first = dataPoints[0] as CborArray
        val maybeValue = first[1] as CborArray

        assertThat(payload.toHex()).isEqualTo(pinnedPayload.toHex())
        assertThat(reply.size).isEqualTo(2)
        assertThat(reply[0].toDiagnosticString()).isEqualTo("3")
        assertThat(dataPoints.size).isEqualTo(TraceForwardFixtures.fullNodeStateDataPoints().size)
        assertThat(first[0].toDiagnosticString()).isEqualTo("\"connectionManager.outgoingConns\"")
        assertThat(maybeValue.size).isEqualTo(1)
        assertThat((maybeValue[0] as CborByteString).toByteArray().decodeToString()).isEqualTo("12")
    }

    @Test
    fun msgDoneBuildsExpectedCborShape() {
        val payload = TraceForwardFixtures.msgDone()
        val done = payload.readSingleCborArray()

        assertThat(payload.toHex()).isEqualTo("8102")
        assertThat(done.size).isEqualTo(1)
        assertThat(done[0].toDiagnosticString()).isEqualTo("2")
    }

    @Test
    fun adoptedBlockFixtureMatchesPinnedNamespaceAndKind() {
        val traceObject = TraceForwardFixtures.adoptedBlockTraceObject()
        val traceObjectJson = JSONObject(traceObject.traceObjectJson)

        assertThat(traceObject.namespace()).containsExactly("Forge.Loop.AdoptedBlock")
        assertThat(traceObjectJson.has("data")).isTrue()
        assertThat(traceObject.toMachineJson()).contains("\"kind\":\"TraceAdoptedBlock\"")
        assertThat(traceObject.toMachineJson()).contains("\"slot\":7403221")
        assertThat(traceObject.toMachineJson()).contains("\"blockHash\":")
    }

    @Test
    fun negativeTraceObjectFixturesStayDeterministic() {
        val malformed = TraceForwardFixtures.malformedMachineJsonTraceObject()
        val unknownNamespace = TraceForwardFixtures.unknownNamespaceTraceObject()
        val missingBlockHash = TraceForwardFixtures.missingBlockHashTraceObject()
        val wrongKind = TraceForwardFixtures.wrongKindTraceObject()
        val nonNumericSlot = TraceForwardFixtures.nonNumericSlotTraceObject()
        val wrapperOnlyBlockHash = TraceForwardFixtures.wrapperOnlyBlockHashTraceObject()

        assertThat(malformed.namespace()).containsExactly("Forge.Loop.AdoptedBlock")
        assertThat(malformed.toMachineJson()).endsWith(",")
        assertThat(unknownNamespace.namespace()).containsExactly("Some.Unknown.Namespace")
        assertThat(unknownNamespace.toMachineJson()).contains("\"SomeOtherEvent\"")
        assertThat(missingBlockHash.toMachineJson()).doesNotContain("blockHash")
        assertThat(wrongKind.namespace()).containsExactly("Forge.Loop.AdoptedBlock")
        assertThat(wrongKind.toMachineJson()).contains("\"SomeOtherEvent\"")
        assertThat(nonNumericSlot.toMachineJson()).contains("\"slot\":\"oops\"")
        assertThat(wrapperOnlyBlockHash.traceObjectJson).contains("\"blockHash\":\"wrapper-value\"")
    }

    @Test
    fun negativeNodeStateFixturesStayDeterministic() {
        val missingReply = TraceForwardFixtures.missingNodeStateKeyReply().readSingleCborArray()
        val nothingReply = TraceForwardFixtures.nothingNodeStateValueReply().readSingleCborArray()
        val malformedReply = TraceForwardFixtures.malformedNodeStateScalarReply().readSingleCborArray()
        val overflowingReply = TraceForwardFixtures.overflowingNodeStateReply().readSingleCborArray()

        assertThat((missingReply[1] as CborArray).size).isEqualTo(7)
        assertThat((((nothingReply[1] as CborArray)[5] as CborArray)[1] as CborArray).size).isEqualTo(0)
        assertThat(
            (
                ((((malformedReply[1] as CborArray)[4] as CborArray)[1] as CborArray)[0] as CborByteString)
                    .toByteArray()
                    .decodeToString()
            )
        ).isEqualTo("\"oops\"")
        assertThat(
            (
                ((((overflowingReply[1] as CborArray)[0] as CborArray)[1] as CborArray)[0] as CborByteString)
                    .toByteArray()
                    .decodeToString()
            )
        ).isEqualTo("2147483648")
    }

    @Test
    fun pinnedNodeStateWireBytesStayAnchoredToLiteralHex() {
        assertThat(TraceForwardFixtures.pinnedNodeStateRequest().toHex()).isEqualTo(
            TraceForwardFixtures.msgDataPointsRequest(NodeStateDataPointDecoder.REQUESTED_NAMES).toHex()
        )
        assertThat(TraceForwardFixtures.pinnedNodeStateReply().toHex()).isEqualTo(
            TraceForwardFixtures.msgDataPointsReply(*TraceForwardFixtures.fullNodeStateDataPoints().toTypedArray()).toHex()
        )
    }

    private fun ByteArray.readSingleCborArray(): CborArray = JormanagerCbor.decodeProtocol(this) as CborArray

    private fun ByteArray.toHex(): String = joinToString(separator = "") { "%02x".format(it) }
}
