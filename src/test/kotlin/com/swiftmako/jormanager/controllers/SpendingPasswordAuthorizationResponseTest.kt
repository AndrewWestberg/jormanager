package com.swiftmako.jormanager.controllers

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.InvalidSpendingPasswordException
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.LeiosInstallRequest
import com.swiftmako.jormanager.model.LeiosKeyRequest
import com.swiftmako.jormanager.model.NodeVoteSelection
import com.swiftmako.jormanager.services.LeiosInstallationService
import com.swiftmako.jormanager.services.LeiosKeyService
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

class SpendingPasswordAuthorizationResponseTest {
    private val json = jacksonObjectMapper()

    @Test
    fun socketResponseMapsInvalidSpendingPasswordToInvalidPasswordCode() {
        val response = SocketResponse.Error("submittransaction", InvalidSpendingPasswordException())
        assertThat(response.exception.code).isEqualTo("INVALID_PASSWORD")
        assertThat(response.exception.message).isEqualTo("Invalid spending password!")
        assertThat(response.exception.retryDisposition).isEqualTo("retry")
    }

    @Test
    fun privilegedAdminControllersSurfaceInvalidPasswordInsteadOfGenericOrUncertainErrors() {
        val walletUtils = mockk<WalletUtils>()
        every { walletUtils.isValidSpendingPassword("wrong") } returns false
        val requestId = UUID.randomUUID().toString()

        val retirementController =
            PoolRetirementController(
                json = json,
                nodes = mockk(relaxed = true),
                hosts = mockk(relaxed = true),
                files = mockk(relaxed = true),
                wallets = mockk(relaxed = true),
                eras = mockk(relaxed = true),
                walletUtils = walletUtils,
                builder = mockk(relaxed = true),
                parameters = mockk(relaxed = true),
                ledger = mockk(relaxed = true),
            )
        val retireResponse =
            retirementController.submitMessage(
                PoolRetirementController.SubmitRequest(requestId, 1L, 2L, "500", "wrong"),
            ) as SocketResponse.Error
        assertThat(retireResponse.exception.code).isEqualTo("INVALID_PASSWORD")
        assertThat(retireResponse.exception.message).isEqualTo("Invalid spending password!")
        assertThat(retireResponse.exception.requestId).isEqualTo(requestId)

        val governanceController =
            GovernanceController(
                nodes = mockk(relaxed = true),
                hosts = mockk(relaxed = true),
                files = mockk(relaxed = true),
                wallets = mockk(relaxed = true),
                eras = mockk(relaxed = true),
                parameters = mockk(relaxed = true),
                walletUtils = walletUtils,
                builder = mockk(relaxed = true),
                ledger = mockk(relaxed = true),
                nodeController = mockk(relaxed = true),
                json = json,
            )
        val govResponse =
            governanceController.receiveSubmit(
                GovernanceController.SubmitRequest(
                    requestId = requestId,
                    request =
                        GovernanceController.VoteRequest(
                            govActionId = "gov_action1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq6k4hyp",
                            votes = listOf(NodeVoteSelection(nodeId = 1L, vote = "YES")),
                            feesAccountId = 2L,
                            rationale = null,
                        ),
                    spendingPassword = "wrong",
                ),
            ) as SocketResponse.Error
        assertThat(govResponse.exception.code).isEqualTo("INVALID_PASSWORD")
        assertThat(govResponse.exception.message).isEqualTo("Invalid spending password!")
        assertThat(govResponse.exception.requestId).isEqualTo(requestId)

        val registrationController =
            PoolRegistrationController(
                json = json,
                nodes = mockk(relaxed = true),
                hosts = mockk(relaxed = true),
                files = mockk(relaxed = true),
                wallets = mockk(relaxed = true),
                eras = mockk(relaxed = true),
                parameters = mockk(relaxed = true),
                walletUtils = walletUtils,
                certificates = mockk(relaxed = true),
                builder = mockk(relaxed = true),
                ledger = mockk(relaxed = true),
                nodeController = mockk(relaxed = true),
                relayRepository = mockk(relaxed = true),
                messages = mockk(relaxed = true),
            )
        val regResponse =
            registrationController.submitMessage(
                PoolRegistrationController.SubmitRequest(
                    requestId = requestId,
                    nodeId = 1L,
                    feePayerAccountId = 2L,
                    action = "update",
                    spendingPassword = "wrong",
                ),
            ) as SocketResponse.Error
        assertThat(regResponse.exception.code).isEqualTo("INVALID_PASSWORD")
        assertThat(regResponse.exception.message).isEqualTo("Invalid spending password!")

        val keyService = mockk<LeiosKeyService>()
        val installService = mockk<LeiosInstallationService>()
        val nodes = mockk<com.swiftmako.jormanager.repositories.NodeRepository>()
        val hosts = mockk<com.swiftmako.jormanager.repositories.HostRepository>()
        every { nodes.findById(2L) } returns java.util.Optional.of(mockk(relaxed = true))
        every { hosts.findById(1L) } returns java.util.Optional.of(mockk(relaxed = true))
        every { keyService.prepare(any(), any(), any()) } throws InvalidSpendingPasswordException("Authorization required")
        every { installService.install(any()) } throws InvalidSpendingPasswordException("Authorization required")

        val leiosController =
            LeiosController(
                hosts = hosts,
                nodes = nodes,
                eras = mockk(relaxed = true),
                keys = mockk(relaxed = true),
                observations = mockk(relaxed = true),
                keyService = keyService,
                observationService = mockk(relaxed = true),
                installationService = installService,
                installations = mockk(relaxed = true),
                chainCoordinator = mockk(relaxed = true),
            )
        val target = LeiosController.Target(1L, 2L, "pool", "net")
        val prepResponse =
            leiosController.prepare(LeiosKeyRequest(requestId, target, "prepare", "wrong")) as SocketResponse.Error
        assertThat(prepResponse.exception.code).isEqualTo("INVALID_PASSWORD")
        val installResponse =
            leiosController.install(LeiosInstallRequest(requestId, target, 7L, "wrong")) as SocketResponse.Error
        assertThat(installResponse.exception.code).isEqualTo("INVALID_PASSWORD")
    }

    @Test
    fun relayNodeCreationWrongPasswordSurfacesInvalidPassword() {
        val walletUtils = mockk<WalletUtils>()
        every { walletUtils.isValidSpendingPassword("wrong") } returns false
        val messages = mockk<org.springframework.messaging.simp.SimpMessagingTemplate>()
        val captured = io.mockk.slot<SocketResponse<Any>>()
        every { messages.convertAndSend("/topic/messages", capture(captured)) } returns Unit

        val nodeController =
            NodeController(
                nodeRepository = mockk(relaxed = true),
                hostRepository = mockk(relaxed = true),
                fileRepository = mockk(relaxed = true),
                walletUtils = walletUtils,
                webSocketTemplate = messages,
                nodesChannel = mockk(relaxed = true),
                metadataService = mockk(relaxed = true),
                restClientBuilder = org.springframework.web.client.RestClient
                    .builder(),
                jsonMapper = com.swiftmako.jormanager.jackson.JorManagerJackson
                    .createJsonMapper(),
                cardanoRepository = mockk(relaxed = true),
                nodeConfigurationFiles = mockk(relaxed = true),
                relayRepository = mockk(relaxed = true),
            )
        val requestId = UUID.randomUUID().toString()
        val request =
            com.swiftmako.jormanager.model.CreateNodeRequest(
                requestId = requestId,
                spendingPassword = "wrong",
                color = "#000000",
                hostId = 1L,
                parentId = null,
                name = "relay1",
                isDefault = false,
                type = "relay",
                processorThreads = 2,
                listen = "0.0.0.0",
                port = 3001,
                genesisByronFileId = 1L,
                genesisShelleyFileId = 2L,
                genesisAlonzoFileId = 3L,
                genesisConwayFileId = 4L,
                configFileId = 5L,
                topologyFileId = 6L,
                generateColdKeys = false,
                coldSKey = null,
                coldVKey = null,
                coldCounter = null,
                generateVRFKeys = false,
                vrfSKey = null,
                vrfVKey = null,
                generateKESKeys = false,
                kesSKey = null,
                kesVKey = null,
                registrationFeesAccount = null,
                ownerStakingAccount = null,
                rewardsStakingAccount = null,
                poolPledge = null,
                poolCost = null,
                poolMargin = "0",
                relays = null,
                metadata = null,
                sudoPassword = "",
            )

        org.junit.jupiter.api.assertThrows<RuntimeException> {
            nodeController.createNode(request)
        }
        val error = captured.captured as SocketResponse.Error
        assertThat(error.type).isEqualTo("createnode")
        assertThat(error.exception.code).isEqualTo("INVALID_PASSWORD")
        assertThat(error.exception.message).isEqualTo("Invalid spending password!")
        assertThat(error.exception.requestId).isEqualTo(requestId)
    }
}
