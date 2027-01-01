<template>
  <div id="add_node">
    <div class="jm-page-header">
      <h1 class="jm-page-title">
        {{ parentId != null ? 'Add stake pool' : 'Add node' }}
      </h1>
      <BButton
        variant="secondary"
        @click="handleCancel"
      >
        <font-awesome-icon
          :icon="['fas', 'arrow-left']"
          aria-hidden="true"
        />
        Back to nodes
      </BButton>
    </div>

    <StepWizard
      :steps="wizardSteps"
      :finish-text="parentId != null ? 'Add stake pool' : 'Create node'"
      back-text="Back"
      next-text="Next"
      cancel-text="Cancel"
      :busy="creationBusy"
      :finish-disabled="!connected"
      @complete="onComplete"
      @cancel="handleCancel"
    >
      <!-- Step 1: Node Basics (Always shown) -->
      <template #basics>
        <div class="jm-sub-panel mb-3">
          <h2 class="jm-sub-panel-title">
            Identity &amp; Role
          </h2>
          <div class="jm-form-grid">
            <BFormGroup label="Node Type">
              <BFormRadioGroup
                v-model="formNode.type"
                :state="typeState"
                :disabled="parentId != null"
              >
                <BFormRadio
                  value="relay"
                  class="me-3"
                >
                  <font-awesome-icon
                    :icon="['fas', 'dice-d20']"
                    class="text-secondary me-1"
                    aria-hidden="true"
                  />Relay
                </BFormRadio>
                <BFormRadio
                  value="core"
                  class="me-3"
                >
                  <font-awesome-icon
                    :icon="['fas', 'dice-d20']"
                    class="jm-text-emerald me-1"
                    aria-hidden="true"
                  />Block Producer
                </BFormRadio>
                <BFormRadio
                  v-show="parentId != null"
                  value="pool"
                >
                  <font-awesome-icon
                    :icon="['fas', 'dice-d20']"
                    class="jm-text-cyan me-1"
                    aria-hidden="true"
                  />Stake Pool
                </BFormRadio>
              </BFormRadioGroup>
            </BFormGroup>

            <BFormGroup label="Name (TICKER)">
              <BFormInput
                v-model.trim="formNode.name"
                :state="nameState"
                maxlength="6"
                placeholder="e.g. tickr, relay2, etc..."
                class="jm-mono"
              />
              <BFormInvalidFeedback>{{ nameError }}</BFormInvalidFeedback>
            </BFormGroup>

            <BFormGroup label="Host">
              <BFormSelect
                v-model="formNode.host"
                :state="hostState"
                :options="hostSelectOptions"
                :disabled="parentId != null"
              >
                <template #first>
                  <BFormSelectOption
                    :value="null"
                    disabled
                  >
                    -- Please select an option --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>

            <BFormGroup label="Telemetry Color">
              <div class="d-flex align-items-center gap-3 flex-wrap">
                <BFormInput
                  v-model="formNode.color"
                  type="color"
                  class="jm-color-input"
                />
                <span class="jm-mono small text-secondary">{{ formNode.color }}</span>
                <div
                  v-if="nodeColors.length > 0"
                  class="d-flex align-items-center gap-1 ms-auto"
                >
                  <span class="small text-secondary me-1">In use:</span>
                  <span
                    v-for="(nodeColor, index) in nodeColors"
                    :key="index"
                    class="jm-dot"
                    :style="{ backgroundColor: nodeColor }"
                  />
                </div>
              </div>
            </BFormGroup>
          </div>

          <BFormCheckbox
            v-if="formNode.type === 'relay'"
            v-model="formNode.isDefault"
            class="mt-2"
          >
            Make this node the default for sending transactions
          </BFormCheckbox>
        </div>

        <div class="jm-sub-panel mb-3">
          <h2 class="jm-sub-panel-title">
            Networking &amp; Telemetry
          </h2>
          <div class="jm-form-grid">
            <BFormGroup label="Listen Address">
              <BFormInput
                v-model.trim="formNode.listen"
                :disabled="parentId != null"
                :state="listenState"
                placeholder="e.g. 0.0.0.0, 127.0.0.1, 192.168.16.12"
                class="jm-mono"
              />
            </BFormGroup>

            <BFormGroup label="Node Port">
              <BFormInput
                v-model="formNode.port"
                type="number"
                step="1"
                min="1024"
                max="65535"
                :state="portState"
                placeholder="e.g. 3001"
                :disabled="parentId != null"
                class="jm-mono"
              />
            </BFormGroup>

            <BFormGroup label="Processor Threads">
              <div class="d-flex align-items-center gap-3">
                <BFormInput
                  v-model="formNode.processorThreads"
                  :state="processorThreadsState"
                  :disabled="parentId != null"
                  type="range"
                  min="0"
                  max="8"
                  step="1"
                />
                <span class="jm-pill jm-pill-cyan jm-mono">{{ formNode.processorThreads }} Threads</span>
              </div>
            </BFormGroup>

            <BFormGroup label="Prometheus Bind">
              <BFormRadioGroup
                v-model="formNode.prometheusListen"
                :disabled="parentId != null"
                class="pt-1"
              >
                <BFormRadio
                  value="127.0.0.1"
                  class="me-3"
                >
                  127.0.0.1
                </BFormRadio>
                <BFormRadio value="0.0.0.0">
                  0.0.0.0
                </BFormRadio>
              </BFormRadioGroup>
            </BFormGroup>

            <BFormGroup label="Tracing Listener">
              <BFormCheckbox
                v-model="formNode.enableTracingListener"
                :disabled="parentId != null || formNode.type === 'relay'"
                class="pt-1"
              >
                Enable tracing listener for JorManager
              </BFormCheckbox>
            </BFormGroup>

            <BFormGroup
              v-if="formNode.enableTracingListener"
              label="Tracing Bind"
            >
              <BFormRadioGroup
                v-model="formNode.tracingListen"
                :disabled="parentId != null"
                class="pt-1"
              >
                <BFormRadio
                  value="0.0.0.0"
                  class="me-3"
                >
                  0.0.0.0
                </BFormRadio>
                <BFormRadio value="127.0.0.1">
                  127.0.0.1
                </BFormRadio>
              </BFormRadioGroup>
            </BFormGroup>

            <BFormGroup
              label="Consensus Mode"
              description="Choose GenesisMode or PraosMode for this node's config.json."
            >
              <BFormRadioGroup
                v-model="formNode.consensusMode"
                :disabled="parentId != null"
                class="pt-1"
                data-testid="add-node-consensus-mode"
              >
                <BFormRadio
                  value="GenesisMode"
                  class="me-3"
                >
                  GenesisMode
                </BFormRadio>
                <BFormRadio value="PraosMode">
                  PraosMode
                </BFormRadio>
              </BFormRadioGroup>
            </BFormGroup>
          </div>

          <div
            v-if="showHostNodeVersionWarning"
            class="alert alert-warning mt-3 mb-0"
            data-testid="host-version-warning"
          >
            <div class="fw-semibold mb-1">
              <font-awesome-icon
                :icon="['fas', 'exclamation-triangle']"
                aria-hidden="true"
              />
              Unsupported cardano-node version on {{ selectedHost?.hostname }}
            </div>
            <p class="small mb-2">
              New node creation targets schema v5 configurations and requires
              <span class="jm-mono fw-semibold">cardano-node &gt;= {{ requiredNewNodeVersion }}</span>.
              Detected host version:
              <span class="jm-mono fw-semibold">{{ selectedHost?.cardanoNodeVersion || 'Unverified / Unknown' }}</span>.
            </p>
            <BFormCheckbox
              v-model="formNode.overrideNodeVersionWarning"
              data-testid="override-node-version-checkbox"
            >
              I understand this host does not report cardano-node &gt;= {{ requiredNewNodeVersion }} and explicitly override this warning.
            </BFormCheckbox>
          </div>
        </div>

        <div class="jm-sub-panel">
          <h2 class="jm-sub-panel-title">
            Genesis &amp; Network Configuration Files
          </h2>
          <div class="jm-form-grid">
            <BFormGroup label="Genesis Byron">
              <BFormSelect
                v-model="formNode.genesisByron"
                :state="genesisByronState"
                :options="genesisFileOptions"
                :disabled="parentId != null"
              >
                <template #first>
                  <BFormSelectOption
                    :value="null"
                    disabled
                  >
                    -- Please select --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>

            <BFormGroup label="Genesis Shelley">
              <BFormSelect
                v-model="formNode.genesisShelley"
                :state="genesisShelleyState"
                :options="genesisFileOptions"
                :disabled="parentId != null"
              >
                <template #first>
                  <BFormSelectOption
                    :value="null"
                    disabled
                  >
                    -- Please select --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>

            <BFormGroup label="Genesis Alonzo">
              <BFormSelect
                v-model="formNode.genesisAlonzo"
                :state="genesisAlonzoState"
                :options="genesisFileOptions"
                :disabled="parentId != null"
              >
                <template #first>
                  <BFormSelectOption
                    :value="null"
                    disabled
                  >
                    -- Please select --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>

            <BFormGroup label="Genesis Conway">
              <BFormSelect
                v-model="formNode.genesisConway"
                :state="genesisConwayState"
                :options="genesisFileOptions"
                :disabled="parentId != null"
              >
                <template #first>
                  <BFormSelectOption
                    :value="null"
                    disabled
                  >
                    -- Please select --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>

            <BFormGroup label="Genesis Dijkstra (optional)">
              <BFormSelect
                v-model="formNode.genesisDijkstra"
                :options="jsonFileOptions"
                :disabled="parentId != null"
              >
                <template #first>
                  <BFormSelectOption :value="null">
                    -- None --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>

            <BFormGroup label="Config">
              <BFormSelect
                v-model="formNode.config"
                :state="formNode.config != null"
                :options="jsonFileOptions"
                :disabled="parentId != null"
              >
                <template #first>
                  <BFormSelectOption
                    :value="null"
                    disabled
                  >
                    -- Please select --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>

            <BFormGroup label="Topology">
              <BFormSelect
                v-model="formNode.topology"
                :state="parentId != null ? null : formNode.topology != null"
                :options="jsonFileOptions"
                :disabled="parentId != null"
              >
                <template #first>
                  <BFormSelectOption
                    :value="null"
                    disabled
                  >
                    -- Please select --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>

            <BFormGroup label="Peer snapshot (optional)">
              <BFormSelect
                v-model="formNode.peerSnapshot"
                :options="jsonFileOptions"
                :disabled="parentId != null"
              >
                <template #first>
                  <BFormSelectOption :value="null">
                    -- None --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>
          </div>
        </div>
      </template>

      <!-- Step 2: Pool Keys (Core/Pool only) -->
      <template #keys>
        <div class="jm-key-cards-grid">
          <!-- COLD Keys -->
          <div class="jm-sub-panel">
            <div class="d-flex justify-content-between align-items-center mb-3">
              <h2 class="jm-sub-panel-title mb-0">
                Pool COLD Keys
              </h2>
              <BFormCheckbox
                v-model="formNode.generateColdKeys"
                switch
              >
                Generate
              </BFormCheckbox>
            </div>
            <BFormGroup
              label="skey"
              class="mb-2"
            >
              <input
                type="file"
                class="form-control"
                :disabled="formNode.generateColdKeys"
                @change="handleFileUpload($event, 'coldSKey')"
              >
            </BFormGroup>
            <BFormGroup
              label="vkey"
              class="mb-2"
            >
              <input
                type="file"
                class="form-control"
                :disabled="formNode.generateColdKeys"
                @change="handleFileUpload($event, 'coldVKey')"
              >
            </BFormGroup>
            <BFormGroup label="counter">
              <input
                type="file"
                class="form-control"
                :disabled="formNode.generateColdKeys"
                @change="handleFileUpload($event, 'coldCounter')"
              >
            </BFormGroup>
          </div>

          <!-- VRF Keys -->
          <div class="jm-sub-panel">
            <div class="d-flex justify-content-between align-items-center mb-3">
              <h2 class="jm-sub-panel-title mb-0">
                Pool VRF Keys
              </h2>
              <BFormCheckbox
                v-model="formNode.generateVRFKeys"
                switch
              >
                Generate
              </BFormCheckbox>
            </div>
            <BFormGroup
              label="skey"
              class="mb-2"
            >
              <input
                type="file"
                class="form-control"
                :disabled="formNode.generateVRFKeys"
                @change="handleFileUpload($event, 'vrfSKey')"
              >
            </BFormGroup>
            <BFormGroup label="vkey">
              <input
                type="file"
                class="form-control"
                :disabled="formNode.generateVRFKeys"
                @change="handleFileUpload($event, 'vrfVKey')"
              >
            </BFormGroup>
          </div>

          <!-- KES Keys -->
          <div class="jm-sub-panel">
            <div class="d-flex justify-content-between align-items-center mb-3">
              <h2 class="jm-sub-panel-title mb-0">
                Pool KES Keys
              </h2>
              <BFormCheckbox
                v-model="formNode.generateKESKeys"
                switch
              >
                Generate
              </BFormCheckbox>
            </div>
            <BFormGroup
              label="skey"
              class="mb-2"
            >
              <input
                type="file"
                class="form-control"
                :disabled="formNode.generateKESKeys"
                @change="handleFileUpload($event, 'kesSKey')"
              >
            </BFormGroup>
            <BFormGroup label="vkey">
              <input
                type="file"
                class="form-control"
                :disabled="formNode.generateKESKeys"
                @change="handleFileUpload($event, 'kesVKey')"
              >
            </BFormGroup>
          </div>
        </div>
      </template>

      <!-- Step 3: Pool Config (Core/Pool only) -->
      <template #config>
        <div class="jm-sub-panel mb-3">
          <h2 class="jm-sub-panel-title">
            Staking &amp; Fee Accounts
          </h2>
          <div class="jm-form-grid">
            <BFormGroup label="Fees Account">
              <BFormSelect
                v-model="formNode.registrationFeesAccount"
                :state="registrationFeesAccountState"
                :options="feeAccountOptions"
              >
                <template #first>
                  <BFormSelectOption
                    :value="null"
                    disabled
                  >
                    -- Please select an option --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>

            <BFormGroup label="Owner (Pledge) Account">
              <BFormSelect
                v-model="formNode.ownerStakingAccount"
                :state="ownerStakingAccountState"
                :options="stakingAccountOptions"
              >
                <template #first>
                  <BFormSelectOption
                    :value="null"
                    disabled
                  >
                    -- Please select an option --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>

            <BFormGroup label="Rewards Account">
              <BFormSelect
                v-model="formNode.rewardsStakingAccount"
                :state="rewardsStakingAccountState"
                :options="rewardsAccountOptions"
              >
                <template #first>
                  <BFormSelectOption
                    :value="null"
                    disabled
                  >
                    -- Please select an option --
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </BFormGroup>
          </div>
        </div>

        <div class="jm-sub-panel">
          <h2 class="jm-sub-panel-title">
            Pledge, Cost &amp; Margin
          </h2>
          <div class="jm-form-grid">
            <BFormGroup label="Pledge (lovelace)">
              <BFormInput
                v-model.trim="formNode.poolPledge"
                :state="poolPledgeState"
                inputmode="numeric"
                pattern="0|[1-9][0-9]*"
                placeholder="e.g. 250000000000"
                class="jm-mono"
              />
            </BFormGroup>

            <BFormGroup label="Cost (lovelace)">
              <BFormInput
                v-model.trim="formNode.poolCost"
                :state="poolCostState"
                inputmode="numeric"
                pattern="0|[1-9][0-9]*"
                placeholder="e.g. 340000000"
                class="jm-mono"
              />
            </BFormGroup>

            <BFormGroup label="Margin">
              <div class="d-flex align-items-center gap-3">
                <BFormInput
                  v-model="formNode.poolMargin"
                  :state="poolMarginState"
                  placeholder="e.g. 0.06"
                  type="number"
                  min="0.00"
                  max="1.00"
                  step="0.001"
                  class="jm-mono"
                />
                <span class="jm-pill jm-pill-cyan jm-mono">{{ (Number(formNode.poolMargin || 0) * 100).toFixed(2) }}%</span>
              </div>
            </BFormGroup>
          </div>
        </div>
      </template>

      <!-- Step 4: Relays (Core/Pool only) -->
      <template #relays>
        <div class="d-flex justify-content-between align-items-center mb-3 flex-wrap gap-2">
          <h2 class="jm-sub-panel-title mb-0">
            Relay Topology Registration
          </h2>
          <BButton
            variant="primary"
            size="sm"
            @click="addRelay"
          >
            <font-awesome-icon
              :icon="['fas', 'plus']"
              class="me-1"
              aria-hidden="true"
            />Add Relay
          </BButton>
        </div>

        <div
          v-if="formNode.relays.length === 0"
          class="jm-sub-panel jm-empty-state"
        >
          <div class="jm-empty-icon">
            <font-awesome-icon
              :icon="['fas', 'project-diagram']"
              aria-hidden="true"
            />
          </div>
          <p class="mb-2">
            No relays added yet.
          </p>
          <BButton
            variant="outline-primary"
            size="sm"
            @click="addRelay"
          >
            + Add First Relay
          </BButton>
        </div>

        <div
          v-for="(relay, index) in formNode.relays"
          :key="index"
          class="jm-sub-panel mb-3"
        >
          <div class="d-flex justify-content-between align-items-center mb-2">
            <span class="jm-pill jm-pill-indigo">Relay {{ index + 1 }}</span>
            <BButton
              variant="outline-danger"
              size="sm"
              @click="formNode.relays.splice(index, 1)"
            >
              <font-awesome-icon
                :icon="['fas', 'times']"
                aria-hidden="true"
              />
            </BButton>
          </div>
          <div class="jm-form-grid">
            <BFormGroup label="Address">
              <BFormInput
                v-model.trim="relay.addr"
                :state="relayAddrState(relay.addr)"
                placeholder="e.g. 240.116.25.34, relay1.mystakepool.com"
                class="jm-mono"
              />
            </BFormGroup>
            <BFormGroup label="Port">
              <BFormInput
                v-model="relay.port"
                type="number"
                step="1"
                min="1024"
                max="65535"
                :state="relayPortState(relay.port)"
                placeholder="e.g. 3001"
                class="jm-mono"
              />
            </BFormGroup>
          </div>
        </div>
      </template>

      <!-- Step 5: Metadata (Core/Pool only) -->
      <template #metadata>
        <div class="jm-sub-panel mb-3">
          <h2 class="jm-sub-panel-title">
            Primary Metadata (Required)
          </h2>
          <div class="jm-form-grid">
            <BFormGroup label="Ticker">
              <BFormInput
                v-model.trim="formNode.metadata.ticker"
                :state="tickerState"
                placeholder="e.g. TICKR, ABC1, etc..."
                maxlength="5"
                class="jm-mono"
              />
            </BFormGroup>

            <BFormGroup label="Name">
              <BFormInput
                v-model.trim="formNode.metadata.name"
                :state="metadataNameState"
                placeholder="e.g. My Awesome Stakepool"
                maxlength="50"
              />
            </BFormGroup>

            <BFormGroup
              label="Description"
              class="jm-grid-span-2"
            >
              <BFormInput
                v-model.trim="formNode.metadata.description"
                :state="metadataDescriptionState"
                placeholder="e.g. The best stakepool located in Flippin, Arkansas!"
                maxlength="255"
              />
            </BFormGroup>

            <BFormGroup
              label="Homepage"
              class="jm-grid-span-2"
            >
              <BFormInput
                v-model.trim="formNode.metadata.homepage"
                :state="metadataHomepageState"
                placeholder="e.g. https://flippin-stakes.com"
                class="jm-mono"
              />
            </BFormGroup>
          </div>
        </div>

        <div class="jm-sub-panel mb-3">
          <h2 class="jm-sub-panel-title">
            ITN Ticker Validation (Optional)
          </h2>
          <div class="jm-form-grid">
            <BFormGroup label="ITN Pool prv">
              <input
                ref="itnPrivateFileInput"
                type="file"
                class="form-control"
                @change="handleFileUpload($event, 'itnPrivateKey')"
              >
              <BButton
                v-if="fileContents.itnPrivateKey"
                variant="outline-secondary"
                size="sm"
                class="mt-2"
                @click="clearItnPrivateKey"
              >
                Remove private key
              </BButton>
            </BFormGroup>

            <BFormGroup label="ITN Pool pub">
              <input
                type="file"
                class="form-control"
                @change="handleFileUpload($event, 'itnPublicKey')"
              >
            </BFormGroup>
          </div>
        </div>

        <div class="jm-sub-panel">
          <h2 class="jm-sub-panel-title">
            Extended Metadata (Optional)
          </h2>
          <div class="jm-form-grid">
            <BFormGroup label="Icon 64x64 URL">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.icon64"
                :state="metadataIcon64State"
                placeholder="e.g. https://flippin-stakes.com/icon64.png"
              />
            </BFormGroup>

            <BFormGroup label="Logo URL">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.logo"
                :state="metadataLogoState"
                placeholder="e.g. https://flippin-stakes.com/logo512.png"
              />
            </BFormGroup>

            <BFormGroup label="Location">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.location"
                placeholder="e.g. United States, North America"
              />
            </BFormGroup>

            <BFormGroup label="RSS">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.rss"
                placeholder="e.g. https://flippin-stakes/feed.atom"
              />
            </BFormGroup>

            <BFormGroup label="Twitter">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.social.twitter"
                placeholder="e.g. IOHK_Charles"
              />
            </BFormGroup>

            <BFormGroup label="Telegram">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.social.telegram"
                placeholder="e.g. flippin_stakes_group"
              />
            </BFormGroup>

            <BFormGroup label="Facebook">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.social.facebook"
                placeholder="e.g. flippin_stakes"
              />
            </BFormGroup>

            <BFormGroup label="YouTube">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.social.youtube"
                placeholder="e.g. flippin_stakes"
              />
            </BFormGroup>

            <BFormGroup label="Twitch">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.social.twitch"
                placeholder="e.g. flippin_stakes"
              />
            </BFormGroup>

            <BFormGroup label="Discord">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.social.discord"
                placeholder="e.g. FlippinStakes"
              />
            </BFormGroup>

            <BFormGroup label="GitHub">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.social.github"
                placeholder="e.g. FlippinStakes"
              />
            </BFormGroup>

            <BFormGroup label="Telegram Admin">
              <BFormInput
                v-model.trim="formNode.metadata.extended.telegramAdminHandle"
                placeholder="e.g. CottonEyedJoe"
              />
            </BFormGroup>

            <BFormGroup label="Company Name">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.company.name"
                placeholder="e.g. Flippin Stakes, LLC."
              />
            </BFormGroup>

            <BFormGroup label="Company Address">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.company.addr"
                placeholder="e.g. 123 Backflip Lane"
              />
            </BFormGroup>

            <BFormGroup label="Company City">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.company.city"
                placeholder="e.g. Flippin, AK"
              />
            </BFormGroup>

            <BFormGroup label="Company Country">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.company.country"
                placeholder="e.g. United States"
              />
            </BFormGroup>

            <BFormGroup label="Company ID">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.company.company_id"
                placeholder="e.g. 27-0641272"
              />
            </BFormGroup>

            <BFormGroup label="VAT ID">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.company.vat_id"
                placeholder="e.g. J-30595991-8"
              />
            </BFormGroup>

            <BFormGroup label="About Me">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.about.me"
                placeholder="e.g. 10-year veteran as a DevOps Engineer"
              />
            </BFormGroup>

            <BFormGroup label="About Server">
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.about.server"
                placeholder="e.g. Cloud Hosted at AWS around the world."
              />
            </BFormGroup>

            <BFormGroup
              label="About Company"
              class="jm-grid-span-2"
            >
              <BFormInput
                v-model.trim="formNode.metadata.extended.info.about.company"
                placeholder="e.g. Founded in 2020 for stakepool operations..."
              />
            </BFormGroup>
          </div>
        </div>
      </template>

      <!-- Step 6: Review & Confirm (All node types) -->
      <template #review>
        <div class="jm-sub-panel mb-3">
          <h2 class="jm-sub-panel-title">
            Node Basics Review
          </h2>
          <div class="jm-table-wrapper">
            <table class="table table-sm mb-0">
              <tbody>
                <tr>
                  <th style="width: 30%">
                    Name (TICKER)
                  </th>
                  <td class="jm-mono fw-semibold">
                    {{ formNode.name }}
                  </td>
                </tr>
                <tr>
                  <th>Type</th>
                  <td><span class="text-capitalize jm-pill jm-pill-cyan">{{ formNode.type }}</span></td>
                </tr>
                <tr>
                  <th>Host</th>
                  <td class="jm-mono">
                    {{ selectedHost?.hostname }}
                  </td>
                </tr>
                <tr
                  v-for="file in selectedFiles"
                  :key="file.label"
                >
                  <th>{{ file.label }}</th>
                  <td class="jm-mono">
                    {{ file.name }}
                  </td>
                </tr>
                <tr v-if="formNode.listen">
                  <th>Listen Address</th>
                  <td class="jm-mono">
                    {{ formNode.listen }}
                  </td>
                </tr>
                <tr v-if="formNode.port">
                  <th>Port</th>
                  <td class="jm-mono">
                    {{ formNode.port }}
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <div
          v-if="!connected"
          class="alert alert-warning"
          role="status"
        >
          Live connection paused — node creation submission is disabled until the server reconnects.
        </div>

        <div
          v-if="creationError"
          class="alert alert-danger"
          role="alert"
        >
          {{ creationError }}
        </div>

        <div
          v-if="formNode.type !== 'relay'"
          class="jm-sub-panel mb-3"
        >
          <h2 class="jm-sub-panel-title">
            Pool Configuration &amp; Relays
          </h2>
          <div class="jm-table-wrapper mb-3">
            <table class="table table-sm mb-0">
              <tbody>
                <tr>
                  <th style="width: 30%">
                    Pledge
                  </th>
                  <td class="jm-mono">
                    {{ formNode.poolPledge }}
                  </td>
                </tr>
                <tr>
                  <th>Fixed Cost</th>
                  <td class="jm-mono">
                    {{ formNode.poolCost }}
                  </td>
                </tr>
                <tr>
                  <th>Margin</th>
                  <td class="jm-mono">
                    {{ (Number(formNode.poolMargin || 0) * 100).toFixed(2) }}%
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <div
            v-if="formNode.relays.length > 0"
            class="jm-table-wrapper"
          >
            <table class="table table-sm mb-0">
              <thead>
                <tr>
                  <th>Relay Address</th>
                  <th>Port</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="(relay, idx) in formNode.relays"
                  :key="idx"
                >
                  <td class="jm-mono">
                    {{ relay.addr }}
                  </td>
                  <td class="jm-mono">
                    {{ relay.port }}
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p
            v-else
            class="text-secondary small mb-0"
          >
            No relays configured.
          </p>
        </div>

        <div class="jm-sub-panel">
          <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-2">
            <h2 class="jm-sub-panel-title mb-0">
              SUDO Authentication
            </h2>
            <div
              v-if="selectedHost"
              class="d-flex align-items-center gap-3 flex-wrap small"
              data-testid="wizard-host-preflight-readiness"
            >
              <span class="jm-mono text-light">{{ selectedHost.hostname }}</span>
              <span
                v-if="selectedHost.reachable === true"
                class="jm-text-emerald"
              >
                Reachable
              </span>
              <span
                v-else-if="selectedHost.reachable === false"
                class="jm-pill jm-pill-rose"
              >
                Offline
              </span>
              <span
                v-if="selectedHost.systemdActive === true"
                class="jm-text-emerald"
              >
                Systemd active
              </span>
              <span
                v-else-if="selectedHost.systemdActive === false"
                class="jm-pill jm-pill-amber"
              >
                Systemd inactive
              </span>
              <span
                v-if="selectedHost.passwordlessSudo === true"
                class="jm-text-emerald"
                data-testid="wizard-sudo-status-badge"
              >
                Passwordless sudo
              </span>
              <span
                v-else-if="selectedHost.passwordlessSudo === false"
                class="jm-pill jm-pill-amber"
                data-testid="wizard-sudo-status-badge"
              >
                Sudo password required
              </span>
              <span
                v-else
                class="text-secondary"
                data-testid="wizard-sudo-status-badge"
              >
                Sudo unverified
              </span>
            </div>
          </div>
          <BFormGroup label-cols-md="3">
            <template #label>
              <span>Sudo password</span>
              <span
                v-b-tooltip.hover.top="'Sudo privileges are required to install systemd and logging scripts. Leave blank if passwordless sudo is enabled on this host.'"
                class="jm-help-tip"
                tabindex="0"
                role="img"
                aria-label="Sudo privileges are required to install systemd and logging scripts. Leave blank if passwordless sudo is enabled."
              >
                <font-awesome-icon
                  :icon="['fas', 'circle-question']"
                  aria-hidden="true"
                />
              </span>
            </template>
            <BFormInput
              v-model="formNode.sudoPassword"
              type="password"
              :placeholder="selectedHost?.passwordlessSudo === false ? 'Enter sudo password (required on this host)' : 'Enter sudo password (optional)'"
              autocomplete="off"
            />
          </BFormGroup>
        </div>
      </template>
    </StepWizard>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { storeToRefs } from 'pinia'
import {
  BButton,
  BFormGroup,
  BFormInput,
  BFormSelect,
  BFormSelectOption,
  BFormRadioGroup,
  BFormRadio,
  BFormCheckbox,
  BFormInvalidFeedback
} from 'bootstrap-vue-next'
import StepWizard, { type WizardStep } from '@/components/StepWizard.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'
import { isCustomTracingListen, syncTracingListenForHost } from '@/utils/tracing'
import {
  isCardanoVersionAtLeast,
  isExcludedAuxiliaryFile,
  matchingNetworkFiles,
  maxCardanoVersion,
  MIN_SUPPORTED_NEW_NODE_VERSION
} from '@/utils/nodeFiles'
import { generateUUID } from '@/utils/filters'

interface Relay {
  addr: string | null
  port: number
}

interface Metadata {
  ticker: string | null
  name: string | null
  description: string | null
  homepage: string | null
  extended: {
    itn: {
      publicKey: string | null
      privateKey: string | null
    }
    info: {
      icon64: string | null
      logo: string | null
      location: string | null
      social: {
        twitter: string | null
        telegram: string | null
        facebook: string | null
        youtube: string | null
        twitch: string | null
        discord: string | null
        github: string | null
      }
      company: {
        name: string | null
        addr: string | null
        city: string | null
        country: string | null
        company_id: string | null
        vat_id: string | null
      }
      about: {
        me: string | null
        server: string | null
        company: string | null
      }
      rss: string | null
    }
    telegramAdminHandle: string | null
  }
}

const props = defineProps<{
  parentId?: number | null
}>()

const emit = defineEmits<{
  (e: 'hide-add-node-wizard'): void
}>()

const store = useJorManagerStore()
const { connected, hostSelectOptions, nodes } = storeToRefs(store)
const modalStore = useSpendingPasswordModalStore()

const fileContents = ref<Record<string, File | null>>({})
const itnPrivateFileInput = ref<HTMLInputElement | null>(null)
const hasCustomizedTracingListen = ref(false)
const creationBusy = ref(false)
const creationError = ref('')
let requestId = generateUUID()
let requestSignature = ''
type CreateNodeRequest = typeof formNode.value & { requestId?: string; [key: string]: unknown }
let prepared: { request: CreateNodeRequest; signature: string; sudo: string } | null = null
const privateFileInputs: Record<string, HTMLInputElement> = {}

const formNode = ref({
  spendingPassword: null as string | null,
  sudoPassword: null as string | null,
  parentId: null as number | null,
  color: '#38bdf8',
  host: null as number | null,
  name: '',
  type: null as 'relay' | 'core' | 'pool' | null,
  isDefault: false,
  processorThreads: 0,
  listen: '',
  port: '' as string | number,
  prometheusListen: '127.0.0.1',
  enableTracingListener: true,
  tracingListen: '0.0.0.0',
  consensusMode: 'GenesisMode' as 'GenesisMode' | 'PraosMode',
  overrideNodeVersionWarning: false,
  genesisByron: null as number | null,
  genesisShelley: null as number | null,
  genesisAlonzo: null as number | null,
  genesisConway: null as number | null,
  genesisDijkstra: null as number | null,
  config: null as number | null,
  topology: null as number | null,
  peerSnapshot: null as number | null,
  generateColdKeys: false,
  coldSKey: null as string | null,
  coldVKey: null as string | null,
  coldCounter: null as string | null,
  generateVRFKeys: false,
  vrfSKey: null as string | null,
  vrfVKey: null as string | null,
  generateKESKeys: false,
  kesSKey: null as string | null,
  kesVKey: null as string | null,
  registrationFeesAccount: null as number | null,
  ownerStakingAccount: null as number | null,
  rewardsStakingAccount: null as number | null,
  poolPledge: null as number | string | null,
  poolCost: null as number | string | null,
  poolMargin: 0.05 as number | string | null,
  relays: [] as Relay[],
  metadata: {
    ticker: null,
    name: null,
    description: null,
    homepage: null,
    extended: {
      itn: { publicKey: null, privateKey: null },
      info: {
        icon64: null,
        logo: null,
        location: null,
        social: {
          twitter: null, telegram: null, facebook: null,
          youtube: null, twitch: null, discord: null, github: null
        },
        company: {
          name: null, addr: null, city: null,
          country: null, company_id: null, vat_id: null
        },
        about: { me: null, server: null, company: null },
        rss: null
      },
      telegramAdminHandle: null
    }
  } as Metadata
})

const wizardSteps = computed<WizardStep[]>(() => {
  const steps: WizardStep[] = [
    { key: 'basics', title: 'Node Basics', icon: ['fas', 'dice-d20'], beforeChange: validateStep1 }
  ]
  if (formNode.value.type !== 'relay') {
    steps.push(
      { key: 'keys', title: 'Pool Keys', icon: ['fas', 'key'], beforeChange: validateStep2 },
      { key: 'config', title: 'Pool Config', icon: ['fas', 'percent'], beforeChange: validateStep3 },
      { key: 'relays', title: 'Relays', icon: ['fas', 'project-diagram'], beforeChange: validateStep4 },
      { key: 'metadata', title: 'Metadata', icon: ['fas', 'info-circle'], beforeChange: validateStep5 }
    )
  }
  steps.push({ key: 'review', title: 'Review & Confirm', icon: ['fas', 'check-circle'] })
  return steps
})

const nodeColors = computed(() => nodes.value.map(n => n.color))
const selectedHost = computed(() => store.hosts.find(host => host.id === formNode.value.host) ?? null)
const fileRevision = ref(0)
const intentSignature = computed(() => {
  const { spendingPassword: _spendingPassword, sudoPassword: _sudoPassword, ...details } = formNode.value
  return JSON.stringify(details)
})
const currentSignature = computed(() => JSON.stringify([intentSignature.value, fileRevision.value]))

const keyFileFields = ['coldSKey', 'vrfSKey', 'kesSKey', 'coldVKey', 'coldCounter', 'vrfVKey', 'kesVKey'] as const

async function buildCreateRequest(): Promise<CreateNodeRequest> {
  const request = JSON.parse(JSON.stringify(formNode.value)) as CreateNodeRequest
  request.spendingPassword = ''
  request.sudoPassword = ''
  for (const field of keyFileFields) {
    if (fileContents.value[field]) request[field] = await fileContents.value[field]!.text()
  }
  if (fileContents.value.itnPrivateKey) request.metadata.extended.itn.privateKey = await fileContents.value.itnPrivateKey.text()
  if (fileContents.value.itnPublicKey) request.metadata.extended.itn.publicKey = await fileContents.value.itnPublicKey.text()
  return request
}

watch(() => formNode.value.type, type => {
  if (type !== 'relay') formNode.value.isDefault = false
  if (type === 'relay') formNode.value.enableTracingListener = true
})

watch(intentSignature, signature => {
  if (requestSignature && requestSignature !== signature) {
    requestId = generateUUID()
    requestSignature = ''
  }
}, { flush: 'sync' })

const feeAccountOptions = computed(() => store.registrationFeesSelectOptions())
const stakingAccountOptions = computed(() => store.stakingSelectOptions())
const rewardsAccountOptions = computed(() => store.rewardsSelectOptions())
const jsonFileOptions = computed(() => {
  const filtered = store.files.filter(
    file => /\.json$/i.test(String(file.text)) && !isExcludedAuxiliaryFile(String(file.text))
  )
  if (props.parentId != null) {
    const boundIds = [
      formNode.value.genesisByron,
      formNode.value.genesisShelley,
      formNode.value.genesisAlonzo,
      formNode.value.genesisConway,
      formNode.value.genesisDijkstra,
      formNode.value.config,
      formNode.value.topology,
      formNode.value.peerSnapshot
    ]
    for (const boundId of boundIds) {
      if (boundId == null) continue
      const boundFile = store.files.find(file => file.value === boundId)
      if (boundFile && !filtered.some(file => file.value === boundFile.value)) {
        filtered.push(boundFile)
      }
    }
  }
  return filtered.sort((a, b) => String(a.text).localeCompare(String(b.text)))
})
const genesisFileOptions = jsonFileOptions

const requiredNewNodeVersion = computed(() => {
  const selectedConfig = store.files.find(file => file.value === formNode.value.config)
  return maxCardanoVersion(MIN_SUPPORTED_NEW_NODE_VERSION, selectedConfig?.minNodeVersion)
})

const showHostNodeVersionWarning = computed(() => {
  if (props.parentId != null || !selectedHost.value) return false
  return !isCardanoVersionAtLeast(selectedHost.value.cardanoNodeVersion, requiredNewNodeVersion.value)
})

watch(() => [formNode.value.host, formNode.value.config], () => {
  formNode.value.overrideNodeVersionWarning = false
})

watch(() => formNode.value.genesisByron, id => {
  if (props.parentId != null) return
  const matches = matchingNetworkFiles(id, store.files)
  if (matches) Object.assign(formNode.value, matches)
})

const selectedFiles = computed(() => [
  ['Genesis Byron', formNode.value.genesisByron], ['Genesis Shelley', formNode.value.genesisShelley],
  ['Genesis Alonzo', formNode.value.genesisAlonzo], ['Genesis Conway', formNode.value.genesisConway],
  ['Genesis Dijkstra', formNode.value.genesisDijkstra], ['Config', formNode.value.config],
  ['Topology', formNode.value.topology], ['Peer snapshot', formNode.value.peerSnapshot]
].map(([label, id]) => ({
  label: String(label), name: store.files.find(file => file.value === id)?.text ?? (id == null ? 'None' : `File ${id}`)
})))

const nameError = ref('Name must be 1-6 characters. Use letters, numbers, - or _. Start with a letter or a number.')

// Validation computed properties
const hostState = computed(() => formNode.value.host != null)
const nameState = computed(() => /^[A-Za-z0-9][A-Za-z0-9_-]{0,5}$/.test(formNode.value.name))
const typeState = computed(() => formNode.value.type != null)
const listenState = computed(() => formNode.value.listen?.length > 0 || null)
const portState = computed(() => {
  const port = Number(formNode.value.port)
  return !isNaN(port) && port >= 1024 && port <= 65535
})
const processorThreadsState = computed(() =>
  formNode.value.parentId != null
    ? Number(formNode.value.processorThreads) >= 1
    : Number(formNode.value.processorThreads) >= 2
)
const genesisByronState = computed(() => formNode.value.genesisByron != null)
const genesisShelleyState = computed(() => formNode.value.genesisShelley != null)
const genesisAlonzoState = computed(() => formNode.value.genesisAlonzo != null)
const genesisConwayState = computed(() => formNode.value.genesisConway != null)
const registrationFeesAccountState = computed(() => formNode.value.registrationFeesAccount != null)
const ownerStakingAccountState = computed(() => formNode.value.ownerStakingAccount != null)
const rewardsStakingAccountState = computed(() => formNode.value.rewardsStakingAccount != null)
const NON_NEGATIVE_INTEGER_PATTERN = /^(0|[1-9]\d*)$/
const poolPledgeState = computed(() =>
  formNode.value.poolPledge != null && NON_NEGATIVE_INTEGER_PATTERN.test(String(formNode.value.poolPledge).trim())
)
const poolCostState = computed(() =>
  formNode.value.poolCost != null && NON_NEGATIVE_INTEGER_PATTERN.test(String(formNode.value.poolCost).trim())
)
const POOL_MARGIN_PATTERN = /^(?:0(?:\.\d+)?|1(?:\.0+)?)$/
const poolMarginState = computed(() => {
  if (formNode.value.poolMargin == null) return false
  const raw = String(formNode.value.poolMargin).trim()
  return POOL_MARGIN_PATTERN.test(raw)
})
const tickerState = computed(() => {
  const ticker = formNode.value.metadata.ticker
  return ticker != null && /^[A-Z0-9]{3,5}$/.test(ticker.toUpperCase())
})
const metadataNameState = computed(() => {
  const name = formNode.value.metadata.name
  return name != null && name.length >= 1 && name.length <= 50
})
const metadataDescriptionState = computed(() => {
  const desc = formNode.value.metadata.description
  return desc != null && desc.length >= 1 && desc.length <= 255
})
const metadataHomepageState = computed(() => {
  const hp = formNode.value.metadata.homepage
  return hp != null && hp.startsWith('https://') && hp.length <= 64
})
const metadataIcon64State = computed(() => {
  const icon = formNode.value.metadata.extended.info.icon64?.trim() ?? ''
  return icon === '' ? null : icon.startsWith('https://')
})
const metadataLogoState = computed(() => {
  const logo = formNode.value.metadata.extended.info.logo?.trim() ?? ''
  return logo === '' ? null : logo.startsWith('https://')
})

watch(
  selectedHost,
  () => {
    formNode.value.tracingListen = syncTracingListenForHost(
      formNode.value.tracingListen,
      selectedHost.value,
      hasCustomizedTracingListen.value
    )
  },
  { immediate: true }
)

watch(
  () => formNode.value.tracingListen,
  (nextValue, previousValue) => {
    if (previousValue === undefined) {
      return
    }
    if (isCustomTracingListen(nextValue, selectedHost.value)) {
      hasCustomizedTracingListen.value = true
    }
  }
)

function handleFileUpload(event: Event, field: string) {
  const target = event.target as HTMLInputElement
  if (['coldSKey', 'vrfSKey', 'kesSKey', 'itnPrivateKey'].includes(field)) privateFileInputs[field] = target
  fileContents.value[field] = target.files?.[0] || null
  fileRevision.value++
}

function clearItnPrivateKey() {
  fileContents.value.itnPrivateKey = null
  if (itnPrivateFileInput.value) itnPrivateFileInput.value.value = ''
  fileRevision.value++
}

function relayAddrState(addr: string | null): boolean | null {
  if (!addr) return null
  const ipRegex = /^(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)$/
  const dnsRegex = /^(([a-zA-Z0-9]|[a-zA-Z0-9][a-zA-Z0-9-]*[a-zA-Z0-9])\.)*([A-Za-z0-9]|[A-Za-z0-9][A-Za-z0-9-]*[A-Za-z0-9])$/
  return ipRegex.test(addr) || dnsRegex.test(addr)
}

function relayPortState(port: number): boolean {
  return port >= 1024
}

function addRelay() {
  formNode.value.relays.push({ addr: null, port: 3000 })
}

function validateStep1(): boolean {
  if (!hostState.value || !nameState.value || !typeState.value ||
      !processorThreadsState.value || !listenState.value || !portState.value ||
      !genesisByronState.value || !genesisShelleyState.value ||
      !genesisAlonzoState.value || !genesisConwayState.value ||
      formNode.value.config == null || (formNode.value.parentId == null && formNode.value.topology == null)) {
    store.toastError = { title: 'Error', message: 'You must fill out all required fields.' }
    return false
  }
  if (showHostNodeVersionWarning.value && !formNode.value.overrideNodeVersionWarning) {
    store.toastError = {
      title: 'Unsupported cardano-node version',
      message: `Selected host does not report cardano-node >= ${requiredNewNodeVersion.value}. Upgrade cardano-node or explicitly check the version override.`
    }
    return false
  }
  return true
}

function validateStep2(): boolean {
  if (formNode.value.type === 'relay') return true

  const missingGroups: string[] = []
  if (
    !formNode.value.generateColdKeys &&
    (!fileContents.value.coldSKey || !fileContents.value.coldVKey || !fileContents.value.coldCounter)
  ) {
    missingGroups.push('Pool COLD keys (skey, vkey, counter)')
  }
  if (
    !formNode.value.generateVRFKeys &&
    (!fileContents.value.vrfSKey || !fileContents.value.vrfVKey)
  ) {
    missingGroups.push('Pool VRF keys (skey, vkey)')
  }
  if (
    !formNode.value.generateKESKeys &&
    (!fileContents.value.kesSKey || !fileContents.value.kesVKey)
  ) {
    missingGroups.push('Pool KES keys (skey, vkey)')
  }

  if (missingGroups.length > 0) {
    store.toastError = {
      title: 'Error',
      message: `Upload all required key files or enable key generation (${missingGroups.join(', ')}).`
    }
    return false
  }
  return true
}

function validateStep3(): boolean {
  if (!registrationFeesAccountState.value || !ownerStakingAccountState.value ||
      !rewardsStakingAccountState.value || !poolPledgeState.value ||
      !poolCostState.value || !poolMarginState.value) {
    store.toastError = { title: 'Error', message: 'You must fill out all required fields.' }
    return false
  }
  return true
}

function validateStep4(): boolean {
  for (const relay of formNode.value.relays) {
    if (!relayAddrState(relay.addr) || !relayPortState(relay.port)) {
      store.toastError = { title: 'Error', message: 'Invalid relay configuration.' }
      return false
    }
  }
  return true
}

function validateStep5(): boolean {
  if (!tickerState.value || !metadataNameState.value ||
      !metadataDescriptionState.value || !metadataHomepageState.value ||
      metadataIcon64State.value === false || metadataLogoState.value === false) {
    store.toastError = { title: 'Error', message: 'You must fill out all required fields.' }
    return false
  }
  return true
}

function handleCancel() {
  emit('hide-add-node-wizard')
}

function clearStagedNodeSecrets(action?: { request: CreateNodeRequest; sudo: string } | null) {
  if (action) {
    action.sudo = ''
    for (const field of ['coldSKey', 'vrfSKey', 'kesSKey']) {
      delete action.request[field]
    }
    const metadata = action.request.metadata as Metadata | undefined
    if (metadata?.extended?.itn) {
      metadata.extended.itn.privateKey = null
    }
  }
  prepared = null
  formNode.value.sudoPassword = null
  for (const field of ['coldSKey', 'vrfSKey', 'kesSKey', 'itnPrivateKey']) {
    fileContents.value[field] = null
    if (privateFileInputs[field]) {
      privateFileInputs[field].value = ''
    }
  }
}

function buildNodeActionLabel(): string {
  switch (formNode.value.type) {
    case 'relay': return 'Create Relay'
    case 'pool': return 'Add Stake Pool'
    default: return 'Create Block Producer'
  }
}

function buildNodeSummary(): string {
  if (formNode.value.type === 'relay') {
    return `Endpoint ${formNode.value.listen}:${formNode.value.port}, ${formNode.value.processorThreads} threads`
  }
  const uploadedKeyCount = keyFileFields.filter(field => Boolean(fileContents.value[field])).length
  const generatedGroups = [
    formNode.value.generateColdKeys ? 'COLD' : null,
    formNode.value.generateVRFKeys ? 'VRF' : null,
    formNode.value.generateKESKeys ? 'KES' : null
  ].filter(Boolean)
  const keyDesc = generatedGroups.length === 3
    ? 'Auto-generate COLD/VRF/KES keys'
    : `${uploadedKeyCount} key file${uploadedKeyCount === 1 ? '' : 's'} staged${generatedGroups.length ? ` (+gen ${generatedGroups.join('/')})` : ''}`
  const pledgeAda = formNode.value.poolPledge != null
    ? `₳${(Number(formNode.value.poolPledge) / 1_000_000).toLocaleString()}`
    : '₳0'
  return `${keyDesc}, pledge ${pledgeAda}, ${formNode.value.relays.length} relay${formNode.value.relays.length === 1 ? '' : 's'}`
}

async function authorizeNodeCreation(password: string) {
  if (creationBusy.value || !prepared) {
    throw new Error('Node creation request is not ready.')
  }
  const action = prepared
  if (!store.connected || action.signature !== currentSignature.value) {
    creationError.value = 'The connection or setup changed; submit the form again.'
    throw new Error(creationError.value)
  }
  if (
    !validateStep1() ||
    (formNode.value.type !== 'relay' && (!validateStep2() || !validateStep3() || !validateStep4() || !validateStep5()))
  ) {
    throw new Error(store.toastError?.message || 'Complete all required node fields before submitting.')
  }
  creationBusy.value = true
  creationError.value = ''
  try {
    const result = await store.socketRequest<{ requestId: string; nodeId: number; message: string }>(
      '/jormanager/createnode',
      'createnode',
      { ...action.request, spendingPassword: password, sudoPassword: action.sudo }
    )
    if (result.requestId !== action.request.requestId) {
      throw new Error('Creation response does not match the request')
    }
    clearStagedNodeSecrets(action)
    emit('hide-add-node-wizard')
  } catch (error) {
    creationError.value = error instanceof Error ? error.message : String(error)
    throw error
  } finally {
    creationBusy.value = false
  }
}

async function onComplete() {
  if (creationBusy.value || !store.connected || !validateStep1()) return
  if (
    formNode.value.type !== 'relay' &&
    (!validateStep2() || !validateStep3() || !validateStep4() || !validateStep5())
  ) return
  creationBusy.value = true
  creationError.value = ''
  const signature = currentSignature.value
  let readyToPrompt = false
  try {
    const request = await buildCreateRequest()
    if (signature !== currentSignature.value || !store.connected) return
    requestSignature = intentSignature.value
    request.requestId = requestId
    prepared = { request, signature, sudo: formNode.value.sudoPassword || '' }
    readyToPrompt = true
  } catch (error) {
    creationError.value = error instanceof Error ? error.message : String(error)
  } finally {
    creationBusy.value = false
  }
  if (!readyToPrompt) return
  const hostLabel = selectedHost.value?.hostname || 'selected host'
  await modalStore.requestConfirmation({
    action: 'create-node',
    actionLabel: buildNodeActionLabel(),
    targetLabel: `${formNode.value.name} (${hostLabel})`,
    summaryLabel: formNode.value.type === 'relay' ? 'Configuration' : 'Keys & Pool',
    summaryValue: buildNodeSummary(),
    summaryTone: 'emerald',
    preserveNote: 'Your staged keys and sudo credentials remain intact.',
    onAuthorize: authorizeNodeCreation
  })
}

onMounted(() => {
  store.requestHosts()
  store.requestFileOptions()

  if (props.parentId) {
    formNode.value.parentId = props.parentId
    const parent = nodes.value.find((node) => node.id === props.parentId)
    if (parent) {
      formNode.value.color = parent.color
      formNode.value.type = 'pool'
      formNode.value.host = parent.hostId ?? null
      formNode.value.processorThreads = parent.processorThreads || 2
      formNode.value.listen = parent.listen || '0.0.0.0'
      formNode.value.port = parent.port || 3001
      if (parent.tracingPort !== undefined) {
        formNode.value.enableTracingListener = parent.tracingPort != null
      }
      if (typeof parent.tracingHost === 'string' && parent.tracingHost.length > 0) {
        formNode.value.tracingListen = parent.tracingHost
      }
      formNode.value.genesisByron = parent.genesisByronFileId ?? null
      formNode.value.genesisShelley = parent.genesisShelleyFileId ?? null
      formNode.value.genesisAlonzo = parent.genesisAlonzoFileId ?? null
      formNode.value.genesisConway = parent.genesisConwayFileId ?? null
      formNode.value.genesisDijkstra = parent.genesisDijkstraFileId ?? null
      formNode.value.config = parent.configFileId ?? null
      formNode.value.topology = parent.topologyFileId ?? null
      formNode.value.peerSnapshot = parent.peerSnapshotFileId ?? null
      formNode.value.poolPledge = parent.poolPledge || 0
      formNode.value.poolCost = parent.poolCost || 340000000
      formNode.value.poolMargin = parent.poolMargin || 0.03
    }
  }
})

onUnmounted(() => {
  modalStore.cancelIfAction('create-node')
  clearStagedNodeSecrets(prepared)
  fileContents.value = {}
})
</script>

<style scoped>
.jm-form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0.9rem 1.15rem;
}

.jm-grid-span-2 {
  grid-column: 1 / -1;
}

.jm-key-cards-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 1rem;
}

.jm-color-input {
  width: 48px;
  height: 36px;
  padding: 2px;
  cursor: pointer;
}

@media (max-width: 960px) {
  .jm-key-cards-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 720px) {
  .jm-form-grid {
    grid-template-columns: 1fr;
  }
}
</style>
