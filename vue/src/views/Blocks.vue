<template>
  <div>
    <div class="jm-page-header">
      <h1 class="jm-page-title">
        Blocks
      </h1>
      <div class="jm-action-group">
        <BButton
          v-b-tooltip.hover.bottom="'Calculate the VRF block production schedule for your Stake Pools'"
          variant="primary"
          @click="showLeaderLogsModal"
        >
          <font-awesome-icon
            :icon="['fas', 'clipboard-list']"
            aria-hidden="true"
          />
          Calculate block schedule
        </BButton>
      </div>
    </div>

    <!-- Single Layout-Matched Loading Skeleton -->
    <div
      v-if="blocksLoading && blocks.length === 0"
      class="jm-skeleton-table"
      aria-busy="true"
      aria-label="Loading blocks"
    >
      <div
        v-for="n in 5"
        :key="n"
        class="jm-skeleton-row"
      >
        <div
          class="jm-skeleton-block"
          style="height: 18px; width: 45%;"
        />
        <div
          class="jm-skeleton-block"
          style="height: 18px; width: 70%;"
        />
        <div
          class="jm-skeleton-block"
          style="height: 18px; width: 85%;"
        />
        <div
          class="jm-skeleton-block"
          style="height: 18px; width: 50%;"
        />
        <div
          class="jm-skeleton-block"
          style="height: 18px; width: 65%;"
        />
      </div>
    </div>

    <template v-else>
      <!-- Dijkstra/Leios View Switch (only shown when Leios data is present) -->
      <div
        v-if="hasLeiosData"
        class="jm-leios-tablist"
        role="tablist"
        aria-label="Block views"
        data-testid="blocks-leios-tablist"
        @keydown="onTabKeydown"
      >
        <button
          id="blocks-tab-schedule"
          ref="scheduleTabRef"
          type="button"
          role="tab"
          class="jm-leios-tab"
          :aria-selected="activeTab === 'schedule'"
          :tabindex="activeTab === 'schedule' ? 0 : -1"
          data-testid="blocks-tab-schedule"
          @click="selectTab('schedule')"
        >
          Block Schedule
          <span class="jm-mono small ms-1 opacity-75">{{ totalRows }}</span>
        </button>
        <button
          id="blocks-tab-endorsed"
          ref="endorsedTabRef"
          type="button"
          role="tab"
          class="jm-leios-tab"
          :aria-selected="activeTab === 'endorsed'"
          :tabindex="activeTab === 'endorsed' ? 0 : -1"
          data-testid="blocks-tab-endorsed"
          @click="selectTab('endorsed')"
        >
          Endorsed Blocks
          <span class="jm-mono small ms-1 jm-text-cyan">{{ endorsedTabCount }}</span>
        </button>
      </div>

      <div
        v-if="!hasLeiosData || activeTab === 'schedule'"
        :role="hasLeiosData ? 'tabpanel' : undefined"
        :aria-labelledby="hasLeiosData ? 'blocks-tab-schedule' : undefined"
      >
        <!-- Borderless Inline URL-Synced Filter Toolbar -->
        <div class="jm-blocks-toolbar">
          <div class="jm-blocks-selects">
            <div class="jm-inline-field">
              <label
                for="blocks-epoch-select"
                class="jm-inline-label"
              >Epoch</label>
              <BFormSelect
                id="blocks-epoch-select"
                v-model="selectedEpoch"
                size="sm"
                class="jm-inline-select"
                :options="epochOptions"
              >
                <template #first>
                  <BFormSelectOption :value="null">
                    Current
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </div>
            <div class="jm-inline-field">
              <label
                for="blocks-pool-select"
                class="jm-inline-label"
              >Stake Pool</label>
              <BFormSelect
                id="blocks-pool-select"
                v-model="selectedPool"
                size="sm"
                class="jm-inline-select"
                :options="coreNodeOptions"
              >
                <template #first>
                  <BFormSelectOption :value="null">
                    All
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </div>
          </div>

          <div
            class="jm-chip-group"
            role="group"
            aria-label="Filter blocks by status"
          >
            <button
              v-for="tab in statusTabs"
              :key="tab.key"
              type="button"
              class="jm-chip-btn"
              :class="{ active: statusFilter === tab.key }"
              @click="statusFilter = tab.key"
            >
              {{ tab.label }}
              <span
                class="jm-mono small ms-1"
                :class="tab.count > 0 ? tab.countClass : 'opacity-50'"
              >{{ tab.count }}</span>
            </button>
          </div>

          <div
            v-if="totalRows > 0"
            class="jm-blocks-summary"
          >
            <span
              v-if="hasLeiosData && myPoolsSummary && myPoolsSummary.announcedEbs > 0"
              class="small jm-text-cyan"
              data-testid="blocks-eb-inline-summary"
            >
              <span class="jm-mono fw-semibold">{{ myPoolsSummary.certifiedEbs }}/{{ myPoolsSummary.announcedEbs }}</span> EBs certified
            </span>
            <span
              v-if="finalizedRows > 0"
              class="small jm-text-emerald"
            >
              <span class="jm-mono fw-semibold">{{ successRate.toFixed(1) }}%</span>
              (<span class="jm-mono">{{ forgedRows + completedRows }}/{{ finalizedRows }}</span>)
            </span>
            <span
              v-else
              class="small text-secondary"
            >
              <span class="jm-mono">{{ pendingRows }}</span> pending
            </span>
            <div
              class="jm-dist-bar"
              aria-hidden="true"
            >
              <div
                v-if="forgedRows"
                :style="{ width: pct(forgedRows), background: 'var(--jm-emerald)' }"
              />
              <div
                v-if="completedRows"
                :style="{ width: pct(completedRows), background: 'var(--jm-cyan)' }"
              />
              <div
                v-if="pendingRows"
                :style="{ width: pct(pendingRows), background: 'var(--jm-text-muted)' }"
              />
              <div
                v-if="orphanedRows"
                :style="{ width: pct(orphanedRows), background: 'var(--jm-amber)' }"
              />
              <div
                v-if="missedRows"
                :style="{ width: pct(missedRows), background: 'var(--jm-rose)' }"
              />
            </div>
          </div>
        </div>

        <!-- Dominant Focal Point: Block History Table -->
        <div
          v-if="displayedBlocks.length > 0"
          class="jm-table-wrapper"
          tabindex="0"
          role="region"
          aria-label="Block Production Schedule"
        >
          <BTable
            small
            hover
            striped
            :items="displayedBlocks"
            :fields="fields"
          >
            <template #cell(num)="{ index }">
              <span class="jm-mono text-secondary">{{ displayedBlocks.length - index }}</span>
            </template>
            <template #cell(status)="{ value }">
              <span
                v-if="isStatusException(String(value))"
                class="jm-pill"
                :class="blockExceptionPillClass(String(value))"
              >
                <font-awesome-icon
                  :icon="blockIcon(String(value))"
                  aria-hidden="true"
                />
                {{ startCase(String(value)) }}
              </span>
              <span
                v-else
                class="jm-block-status-inline"
                :class="blockStatusTextClass(String(value))"
              >
                <font-awesome-icon
                  :icon="blockIcon(String(value))"
                  aria-hidden="true"
                />
                {{ startCase(String(value)) }}
              </span>
            </template>
            <template #cell(at)="{ value }">
              <span class="jm-mono small">{{ value }}</span>
            </template>
            <template #cell(epoch)="{ value }">
              <span class="jm-mono">{{ value }}</span>
            </template>
            <template #cell(slotInEpoch)="{ value }">
              <span class="jm-mono">{{ Number(value).toLocaleString() }}</span>
            </template>
            <template #cell(slot)="{ value }">
              <span class="jm-mono text-secondary">{{ Number(value).toLocaleString() }}</span>
            </template>
            <template #cell(pool)="{ value }">
              <span class="jm-mono fw-semibold">{{ value }}</span>
            </template>
            <template #cell(leios)="{ item }">
              <div
                v-if="item.leios && (item.leios.announcedEbHash || item.leios.certifiedEbHash)"
                class="jm-leios-cell"
              >
                <span
                  v-if="item.leios.announcedEbHash"
                  :class="ebStatusBadgeClass(item.leios.announcedEbStatus)"
                  :title="`Announced EB ${item.leios.announcedEbHash}`"
                >
                  {{ ebStatusLabel(item.leios.announcedEbStatus) }}
                  <span
                    v-if="item.leios.announcedEbStatus === 'certified' && item.leios.announcedEbTxCount != null"
                    class="jm-mono small ms-1"
                  >({{ item.leios.announcedEbTxCount }} txs<template v-if="item.leios.announcedEbTxBytes"> · {{ formatBytes(item.leios.announcedEbTxBytes) }}</template>)</span>
                  <span
                    v-else-if="item.leios.announcedEbSize != null"
                    class="jm-mono small ms-1 opacity-75"
                  >({{ formatBytes(item.leios.announcedEbSize) }})</span>
                </span>
                <span
                  v-if="item.leios.certifiedEbHash"
                  class="jm-block-status-inline jm-text-cyan"
                  :title="`Certified predecessor EB ${item.leios.certifiedEbHash}`"
                >
                  CertRB
                  <span
                    v-if="item.leios.certifiedEbTxCount != null"
                    class="jm-mono small"
                  >(+{{ item.leios.certifiedEbTxCount }} txs)</span>
                </span>
              </div>
              <span
                v-else
                class="text-secondary"
              >—</span>
            </template>
            <template #cell(hash)="{ value }">
              <a
                v-if="value && String(value) !== '' && blockExplorerUrl(String(value))"
                class="jm-addr-chip jm-mono text-decoration-none"
                :href="blockExplorerUrl(String(value))!"
                target="_explorer"
                rel="noopener noreferrer"
              >
                <span>{{ String(value).substring(0, 8) }}…</span>
                <font-awesome-icon
                  :icon="['fas', 'arrow-up-right-from-square']"
                  class="small jm-text-cyan"
                  aria-hidden="true"
                />
              </a>
              <span
                v-else-if="value && String(value) !== ''"
                class="jm-addr-chip jm-mono"
                :title="String(value)"
              >
                {{ String(value).substring(0, 8) }}…
              </span>
              <span
                v-else
                class="text-secondary"
              >—</span>
            </template>
          </BTable>
        </div>

        <div
          v-else
          class="jm-card jm-empty-state"
        >
          <div class="jm-empty-icon">
            <font-awesome-icon
              :icon="['fas', 'cubes']"
              aria-hidden="true"
            />
          </div>
          <h2 class="h6 mb-1">
            No blocks to display
          </h2>
          <p class="small mb-3">
            {{ blocks.length === 0 ? 'Calculate the block schedule to populate upcoming slots for your Stake Pools.' : 'No blocks match the current epoch, Stake Pool, and status filters.' }}
          </p>
          <BButton
            v-if="statusFilter !== 'all'"
            variant="secondary"
            size="sm"
            @click="statusFilter = 'all'"
          >
            Show all statuses
          </BButton>
          <BButton
            v-else-if="blocks.length === 0"
            variant="primary"
            @click="showLeaderLogsModal"
          >
            <font-awesome-icon
              :icon="['fas', 'clipboard-list']"
              aria-hidden="true"
            />
            Calculate block schedule
          </BButton>
        </div>
      </div>

      <!-- Endorsed Blocks Activity Tab Panel (Dijkstra / Leios) -->
      <div
        v-else
        role="tabpanel"
        aria-labelledby="blocks-tab-endorsed"
        data-testid="blocks-endorsed-panel"
      >
        <div class="jm-blocks-toolbar">
          <div class="jm-blocks-selects">
            <div
              v-if="endorsedEpochOptions.length > 0"
              class="jm-inline-field"
            >
              <label
                for="endorsed-epoch-select"
                class="jm-inline-label"
              >Epoch</label>
              <BFormSelect
                id="endorsed-epoch-select"
                v-model="endorsedEpoch"
                size="sm"
                class="jm-inline-select"
                :options="endorsedEpochOptions"
                data-testid="endorsed-epoch-select"
              >
                <template #first>
                  <BFormSelectOption :value="null">
                    {{ defaultEndorsedEpochLabel }}
                  </BFormSelectOption>
                </template>
              </BFormSelect>
            </div>

            <div
              class="jm-chip-group"
              role="group"
              aria-label="Filter endorsed blocks by participation"
            >
              <button
                type="button"
                class="jm-chip-btn"
                :class="{ active: endorsedScope === 'mine' }"
                :aria-pressed="endorsedScope === 'mine'"
                data-testid="endorsed-scope-mine"
                @click="selectEndorsedScope('mine')"
              >
                My Produced
                <span class="jm-mono small ms-1 jm-text-emerald">{{ myEndorsedEntriesCount }}</span>
              </button>
              <button
                type="button"
                class="jm-chip-btn"
                :class="{ active: endorsedScope === 'voted' }"
                :aria-pressed="endorsedScope === 'voted'"
                data-testid="endorsed-scope-voted"
                @click="selectEndorsedScope('voted')"
              >
                My Votes
                <span class="jm-mono small ms-1 jm-text-indigo">{{ myVotedEntriesCount }}</span>
              </button>
              <button
                type="button"
                class="jm-chip-btn"
                :class="{ active: endorsedScope === 'all' }"
                :aria-pressed="endorsedScope === 'all'"
                data-testid="endorsed-scope-all"
                @click="selectEndorsedScope('all')"
              >
                All Network
                <span class="jm-mono small ms-1 jm-text-cyan">{{ allEndorsedEntriesCount }}</span>
              </button>
            </div>
          </div>

          <div
            v-if="endorsedEpoch != null && leiosEpochActivityLoading"
            class="small text-secondary"
            role="status"
            data-testid="endorsed-epoch-loading"
          >
            Loading epoch {{ endorsedEpoch }}…
          </div>
          <div
            v-else-if="activeEndorsedSummary"
            class="jm-leios-summary-strip"
            data-testid="endorsed-summary-strip"
          >
            <span class="small text-secondary">
              Epoch <strong class="jm-mono text-light">{{ displayedLeiosActivity?.summary?.epoch ?? '—' }}</strong>:
            </span>
            <span class="small jm-text-emerald">
              <span class="jm-mono fw-semibold">{{ activeEndorsedSummary.certifiedEbs }}</span> certified
            </span>
            <span class="small text-secondary">
              / <span class="jm-mono">{{ activeEndorsedSummary.announcedEbs }}</span> announced
              <template v-if="activeEndorsedSummary.announcedEbs > 0">
                (<span class="jm-mono">{{ ((activeEndorsedSummary.certifiedEbs / activeEndorsedSummary.announcedEbs) * 100).toFixed(1) }}%</span>)
              </template>
            </span>
            <span
              v-if="activeEndorsedSummary.uncertifiedEbs > 0"
              class="small jm-text-amber"
            >
              <span class="jm-mono">{{ activeEndorsedSummary.uncertifiedEbs }}</span> uncertified
            </span>
            <span class="small jm-text-cyan">
              <span class="jm-mono">{{ activeEndorsedSummary.certRbs }}</span> CertRBs
            </span>
            <span class="small text-secondary">
              <span class="jm-mono text-light">{{ activeEndorsedSummary.endorsedTxs.toLocaleString() }}</span> endorsed txs
              ({{ formatBytes(activeEndorsedSummary.endorsedBytes) }})
            </span>
            <span
              v-if="hasDisplayedMyVotes"
              class="small jm-leios-votes-summary"
              data-testid="endorsed-my-votes-summary"
            >
              <span class="jm-text-emerald">
                My Votes: <span class="jm-mono fw-semibold">{{ displayedMyVotes?.votesCast ?? 0 }}</span> cast
                (<span class="jm-mono">{{ myVotesSummaryDenominatorText }}</span>)
              </span>
              <span
                v-if="(displayedMyVotes?.votesSkipped ?? 0) > 0"
                class="jm-pill jm-pill-amber ms-1"
              >
                <span class="jm-mono">{{ displayedMyVotes?.votesSkipped }}</span> skipped
              </span>
            </span>
          </div>
        </div>

        <div
          v-if="activeReadiness && activeReadiness.totalPools > 0"
          class="jm-leios-readiness-strip"
          data-testid="endorsed-readiness-strip"
        >
          <span
            v-if="activeReadiness.blsActivePools === activeReadiness.totalPools"
            class="small jm-text-emerald fw-semibold"
          >
            BLS active on <span class="jm-mono">{{ activeReadiness.blsActivePools }}/{{ activeReadiness.totalPools }}</span> pool{{ activeReadiness.totalPools === 1 ? '' : 's' }}
          </span>
          <router-link
            v-else
            to="/nodes"
            class="jm-pill jm-pill-amber text-decoration-none"
            data-testid="endorsed-readiness-bls-warning"
          >
            <span class="jm-mono">{{ activeReadiness.blsActivePools }}/{{ activeReadiness.totalPools }}</span> pools BLS active
          </router-link>

          <span
            v-if="activeReadiness.committeeCheckedPools > 0"
            class="small text-secondary"
            data-testid="endorsed-readiness-committee"
          >
            <span class="jm-mono text-light">{{ activeReadiness.committeeSelectedPools }}/{{ activeReadiness.committeeCheckedPools }}</span> on Leios committee
          </span>

          <router-link
            v-if="activeReadiness.pendingRestartProducers > 0"
            to="/nodes"
            class="jm-pill jm-pill-amber text-decoration-none"
            data-testid="endorsed-readiness-restart-warning"
          >
            <span class="jm-mono">{{ activeReadiness.pendingRestartProducers }}</span> pending restart
          </router-link>

          <router-link
            v-if="activeReadiness.totalProducers > 0 && activeReadiness.tracingConfiguredProducers < activeReadiness.totalProducers"
            to="/nodes"
            class="jm-pill jm-pill-amber text-decoration-none"
            data-testid="endorsed-readiness-tracing-warning"
          >
            Enable Leios tracing to record vote activity
          </router-link>

          <span
            v-if="isQuietCurrentEpoch"
            class="small text-secondary"
            data-testid="endorsed-quiet-epoch-note"
          >
            Epoch <span class="jm-mono text-light">{{ quietCurrentEpoch }}</span> has 0 network EBs so far — EBs are only forged when mempool traffic overflows a ranking block.
          </span>
        </div>

        <div
          v-if="endorsedEpoch != null && leiosEpochActivityLoading"
          class="jm-card jm-empty-state"
          role="status"
          data-testid="endorsed-epoch-table-loading"
        >
          <p class="small text-secondary mb-0">
            Loading endorsed blocks for epoch <span class="jm-mono text-light">{{ endorsedEpoch }}</span>…
          </p>
        </div>

        <div
          v-else-if="endorsedEpoch != null && leiosEpochActivityError"
          class="alert alert-danger py-2 small"
          role="alert"
          data-testid="endorsed-epoch-error"
        >
          {{ leiosEpochActivityError }}
        </div>

        <div
          v-else-if="displayedEndorsedEntries.length > 0"
          class="jm-table-wrapper"
          tabindex="0"
          role="region"
          aria-label="Endorsed Blocks Activity"
        >
          <BTable
            small
            hover
            striped
            :items="displayedEndorsedEntries"
            :fields="endorsedFields"
          >
            <template #cell(at)="{ value }">
              <span class="jm-mono small">{{ value || '—' }}</span>
            </template>
            <template #cell(epoch)="{ value }">
              <span class="jm-mono">{{ Number(value) >= 0 ? value : '—' }}</span>
            </template>
            <template #cell(slot)="{ value }">
              <span class="jm-mono text-secondary">{{ Number(value).toLocaleString() }}</span>
            </template>
            <template #cell(pool)="{ item }">
              <span
                v-if="item.poolName"
                class="jm-mono fw-semibold jm-text-emerald"
              >{{ item.poolName }}</span>
              <span
                v-else
                class="jm-mono small text-secondary"
                :title="item.poolId"
              >{{ item.poolId ? `${item.poolId.substring(0, 10)}…` : '—' }}</span>
            </template>
            <template #cell(outcome)="{ item }">
              <div class="jm-leios-cell">
                <span
                  v-if="item.leios.announcedEbHash"
                  :class="ebStatusBadgeClass(item.leios.announcedEbStatus)"
                  :title="`Announced EB ${item.leios.announcedEbHash}`"
                >
                  {{ ebStatusLabel(item.leios.announcedEbStatus) }}
                </span>
                <span
                  v-if="item.leios.certifiedEbHash"
                  class="jm-block-status-inline jm-text-cyan"
                  :title="`Certified predecessor EB ${item.leios.certifiedEbHash}`"
                >
                  CertRB
                </span>
              </div>
            </template>
            <template #cell(myVotes)="{ item }">
              <div class="jm-leios-cell">
                <template v-if="(item.myVotes?.votesCast ?? 0) > 0">
                  <span
                    class="jm-block-status-inline jm-text-emerald"
                    :title="formatEntryVoteTooltip(item.myVotes!)"
                  >
                    {{ formatEntryVoteLabel(item.myVotes!) }}
                  </span>
                  <span
                    v-if="(item.myVotes?.votesSkipped ?? 0) > 0"
                    class="jm-pill jm-pill-amber"
                    :title="formatEntrySkipTooltip(item.myVotes!)"
                  >
                    +{{ item.myVotes!.votesSkipped }} skipped
                  </span>
                </template>
                <span
                  v-else-if="(item.myVotes?.votesSkipped ?? 0) > 0"
                  class="jm-pill jm-pill-amber"
                  :title="formatEntrySkipTooltip(item.myVotes!)"
                >
                  Skipped{{ item.myVotes!.skipReasons.length > 0 ? `: ${item.myVotes!.skipReasons[0]}` : '' }}
                </span>
                <span
                  v-else-if="!item.leios.announcedEbHash && item.leios.certifiedEbHash"
                  class="text-secondary"
                  title="CertRB only (no new EB announced to vote on)"
                >—</span>
                <span
                  v-else
                  class="text-secondary"
                  title="No local vote recorded for this EB"
                >—</span>
              </div>
            </template>
            <template #cell(payload)="{ item }">
              <span class="jm-mono small">
                <template v-if="item.leios.announcedEbStatus === 'certified' && item.leios.announcedEbTxCount != null">
                  {{ item.leios.announcedEbTxCount }} txs · {{ formatBytes(item.leios.announcedEbTxBytes ?? 0) }}
                </template>
                <template v-else-if="item.leios.certifiedEbTxCount != null">
                  +{{ item.leios.certifiedEbTxCount }} txs · {{ formatBytes(item.leios.certifiedEbTxBytes ?? 0) }}
                </template>
                <template v-else-if="item.leios.announcedEbSize != null">
                  {{ formatBytes(item.leios.announcedEbSize) }}
                </template>
                <template v-else>—</template>
              </span>
            </template>
            <template #cell(ebHash)="{ item }">
              <span
                v-if="item.leios.announcedEbHash || item.leios.certifiedEbHash"
                class="jm-addr-chip jm-mono"
                :title="item.leios.announcedEbHash ?? item.leios.certifiedEbHash ?? undefined"
              >
                {{ (item.leios.announcedEbHash ?? item.leios.certifiedEbHash ?? '').substring(0, 8) }}…
              </span>
              <span
                v-else
                class="text-secondary"
              >—</span>
            </template>
            <template #cell(blockHash)="{ value }">
              <a
                v-if="value && blockExplorerUrl(String(value))"
                class="jm-addr-chip jm-mono text-decoration-none"
                :href="blockExplorerUrl(String(value))!"
                target="_explorer"
                rel="noopener noreferrer"
              >
                <span>{{ String(value).substring(0, 8) }}…</span>
                <font-awesome-icon
                  :icon="['fas', 'arrow-up-right-from-square']"
                  class="small jm-text-cyan"
                  aria-hidden="true"
                />
              </a>
              <span
                v-else-if="value"
                class="jm-addr-chip jm-mono"
                :title="String(value)"
              >
                {{ String(value).substring(0, 8) }}…
              </span>
              <span
                v-else
                class="text-secondary"
              >—</span>
            </template>
          </BTable>
        </div>

        <div
          v-else
          class="jm-card jm-empty-state"
        >
          <div class="jm-empty-icon">
            <font-awesome-icon
              :icon="['fas', 'cubes']"
              aria-hidden="true"
            />
          </div>
          <template v-if="allEndorsedEntriesCount === 0">
            <h2 class="h6 mb-1">
              No endorsed blocks recorded{{ displayedSummaryEpoch != null ? ` in Epoch ${displayedSummaryEpoch}` : '' }} yet
            </h2>
            <p class="small mb-3">
              Endorser Blocks are only forged when network mempool traffic overflows a regular ranking block.
            </p>
          </template>
          <template v-else-if="endorsedScope === 'mine'">
            <h2 class="h6 mb-1">
              No endorsed blocks produced by your pools
            </h2>
            <p class="small mb-3">
              <template v-if="(displayedMyVotes?.votesCast ?? 0) > 0">
                Your pools cast <strong class="jm-mono text-light">{{ displayedMyVotes!.votesCast }}</strong> BLS vote{{ displayedMyVotes!.votesCast === 1 ? '' : 's' }}
                across <strong class="jm-mono text-light">{{ displayedMyVotes!.distinctEbsVoted }}</strong> Endorser Block{{ displayedMyVotes!.distinctEbsVoted === 1 ? '' : 's' }}{{ displayedSummaryEpoch != null ? ` in Epoch ${displayedSummaryEpoch}` : '' }}.
                Producing an EB only occurs when one of your pools is elected slot leader while mempool traffic overflows a ranking block.
              </template>
              <template v-else>
                Producing an Endorser Block only occurs when one of your pools is elected slot leader while mempool traffic overflows a ranking block.
              </template>
            </p>
            <div class="d-flex align-items-center justify-content-center gap-2 flex-wrap">
              <BButton
                v-if="myVotedEntriesCount > 0"
                variant="primary"
                size="sm"
                data-testid="endorsed-empty-view-votes-btn"
                @click="selectEndorsedScope('voted')"
              >
                View my votes ({{ myVotedEntriesCount }})
              </BButton>
              <BButton
                variant="secondary"
                size="sm"
                data-testid="endorsed-empty-view-all-btn"
                @click="selectEndorsedScope('all')"
              >
                View all network endorsed blocks
              </BButton>
            </div>
          </template>
          <template v-else-if="endorsedScope === 'voted'">
            <h2 class="h6 mb-1">
              No BLS votes recorded in this view
            </h2>
            <p class="small mb-3">
              <template v-if="activeReadiness && activeReadiness.totalProducers > 0 && activeReadiness.tracingConfiguredProducers < activeReadiness.totalProducers">
                Enable Leios tracing in Node Config (<span class="jm-mono">Leios.Voting.*</span> at <span class="jm-mono">Info</span>) and restart your producer to record BLS vote activity here.
              </template>
              <template v-else>
                No local BLS vote telemetry was recorded for the Endorser Blocks in this view.
              </template>
            </p>
            <BButton
              variant="secondary"
              size="sm"
              @click="selectEndorsedScope('all')"
            >
              View all network endorsed blocks
            </BButton>
          </template>
          <template v-else>
            <h2 class="h6 mb-1">
              No endorsed blocks recorded
            </h2>
            <p class="small mb-3">
              No Leios Endorser Block announcements or certifications have been observed yet.
            </p>
          </template>
        </div>
      </div>
    </template>

    <!-- Calculate Block Schedule Modal (inline spending-password step, zero nesting) -->
    <BModal
      id="modal-leader-logs"
      v-model="showLeaderLogs"
      :title="scheduleStep === 1 ? 'Calculate block schedule' : 'Authorize block schedule'"
      :no-close-on-backdrop="true"
      :no-close-on-esc="scheduleBusy"
      :no-header-close="scheduleBusy"
      :no-footer="scheduleStep === 2"
      ok-title="Calculate block schedule"
      @ok.prevent="advanceToScheduleAuth"
      @hidden="resetScheduleModal"
    >
      <BFormGroup
        v-if="scheduleStep === 1"
        label="Epoch scope"
      >
        <BFormRadioGroup v-model="formLeaderLogs.requestType">
          <BFormRadio
            value="currentEpoch"
            class="me-3"
          >
            <font-awesome-icon
              :icon="['fas', 'clipboard-list']"
              class="me-1"
              aria-hidden="true"
            />Current epoch
          </BFormRadio>
          <BFormRadio value="futureEpoch">
            <font-awesome-icon
              :icon="['fas', 'hat-wizard']"
              class="me-1"
              aria-hidden="true"
            />Future epoch
          </BFormRadio>
        </BFormRadioGroup>
      </BFormGroup>

      <SpendingPasswordStep
        v-else
        ref="authStepRef"
        action-label="Calculate block schedule"
        :target-label="pendingScheduleTarget"
        summary-label="Epoch scope"
        :summary-value="pendingScheduleSummary"
        summary-tone="cyan"
        :busy="scheduleBusy"
        :error-message="scheduleAuthError"
        :error-kind="scheduleAuthErrorKind"
        cancel-label="Back"
        :inline="true"
        :show-header="false"
        @submit="submitInlineScheduleAuth"
        @cancel="scheduleStep = 1; clearScheduleAuthError()"
        @clear-validation-error="clearScheduleValidationError"
      />
    </BModal>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch, onMounted, onUnmounted } from 'vue'
import { storeToRefs } from 'pinia'
import {
  BButton,
  BFormGroup,
  BFormSelect,
  BFormSelectOption,
  BTable,
  BModal,
  BFormRadioGroup,
  BFormRadio,
  type TableFieldRaw
} from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import {
  classifyAuthorizationError,
  type SpendingPasswordErrorKind
} from '@/stores/spendingPasswordModal'
import { useQueryState } from '@/composables/useQueryState'
import { startCase } from '@/utils/filters'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'
import type { Block, LeiosActivityEntry, LeiosEntryVoteSummary } from '@/types'

type BlockStatusFilter = 'all' | 'pending' | 'completed' | 'forged' | 'orphaned' | 'missed'
type BlocksViewTab = 'schedule' | 'endorsed'
type EndorsedScope = 'mine' | 'voted' | 'all'

const store = useJorManagerStore()
const {
  blocks,
  blocksLoading,
  liveEpoch,
  leiosActivity,
  leiosActivityLoading,
  leiosEpochActivity,
  leiosEpochActivityLoading,
  leiosEpochActivityError
} = storeToRefs(store)

const activeTab = useQueryState<BlocksViewTab>('tab', {
  defaultValue: 'schedule',
  parse: (raw) => (raw === 'endorsed' ? 'endorsed' : 'schedule')
})
const endorsedScope = ref<EndorsedScope>('mine')
const userSelectedEndorsedScope = ref(false)
const endorsedEpoch = ref<number | null>(null)
const scheduleTabRef = ref<HTMLButtonElement | null>(null)
const endorsedTabRef = ref<HTMLButtonElement | null>(null)

function selectEndorsedScope(scope: EndorsedScope) {
  userSelectedEndorsedScope.value = true
  endorsedScope.value = scope
}

const selectedEpoch = useQueryState<number | null>('epoch', {
  defaultValue: null,
  parse: (raw) => {
    const num = Number(raw)
    return Number.isFinite(num) ? num : null
  }
})
const selectedPool = useQueryState<string | null>('pool', {
  defaultValue: null,
  parse: (raw) => raw || null
})
const statusFilter = useQueryState<BlockStatusFilter>('status', {
  defaultValue: 'all',
  parse: (raw) => {
    const allowed: BlockStatusFilter[] = ['all', 'pending', 'completed', 'forged', 'orphaned', 'missed']
    return allowed.includes(raw as BlockStatusFilter) ? (raw as BlockStatusFilter) : 'all'
  }
})

const showLeaderLogs = ref(false)
const scheduleStep = ref<1 | 2>(1)
const scheduleBusy = ref(false)
const scheduleAuthError = ref<string | null>(null)
const scheduleAuthErrorKind = ref<SpendingPasswordErrorKind | null>(null)
const authStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)
const pendingScheduleTarget = ref('')
const pendingScheduleSummary = ref('')

const formLeaderLogs = ref({
  requestType: 'currentEpoch'
})

const isKnownNonDijkstraEra = computed(() => {
  const era = leiosActivity.value?.era?.trim().toLowerCase()
  return Boolean(era) && era !== 'dijkstra'
})

const hasLeiosData = computed(() => {
  if (isKnownNonDijkstraEra.value) return false
  return (
    blocks.value.some((block: Block) => block.leios != null) ||
    leiosActivity.value?.era?.toLowerCase() === 'dijkstra' ||
    (leiosActivity.value?.recent?.length ?? 0) > 0
  )
})

const displayedLeiosActivity = computed(() =>
  endorsedEpoch.value != null ? leiosEpochActivity.value : leiosActivity.value
)

const displayedSummaryEpoch = computed(() => displayedLeiosActivity.value?.summary?.epoch ?? null)
const displayedMyVotes = computed(() => displayedLeiosActivity.value?.summary?.myVotes ?? null)
const hasDisplayedMyVotes = computed(
  () => (displayedMyVotes.value?.votesCast ?? 0) > 0 || (displayedMyVotes.value?.votesSkipped ?? 0) > 0
)

const activeReadiness = computed(
  () => displayedLeiosActivity.value?.readiness ?? leiosActivity.value?.readiness ?? null
)

const quietCurrentEpoch = computed(
  () => displayedLeiosActivity.value?.currentEpoch ?? leiosActivity.value?.currentEpoch ?? null
)

const isQuietCurrentEpoch = computed(() => {
  if (leiosEpochActivityLoading.value || !displayedLeiosActivity.value) return false
  const current = quietCurrentEpoch.value
  if (current == null) return false
  const summaryEpoch = displayedSummaryEpoch.value
  if (endorsedEpoch.value == null) {
    return (
      (summaryEpoch != null && current > summaryEpoch) ||
      (summaryEpoch === current && allEndorsedEntriesCount.value === 0)
    )
  }
  return endorsedEpoch.value === current && allEndorsedEntriesCount.value === 0
})

const defaultEndorsedEpochLabel = computed(() => {
  const current = leiosActivity.value?.currentEpoch
  const summaryEpoch = leiosActivity.value?.summary?.epoch
  if (current != null && summaryEpoch != null && current > summaryEpoch) {
    return `Latest activity (Ep ${summaryEpoch})`
  }
  return 'Current'
})

const endorsedEpochOptions = computed(() => {
  const current = leiosActivity.value?.currentEpoch
  const summaryEpoch = leiosActivity.value?.summary?.epoch
  return (leiosActivity.value?.availableEpochs ?? []).map((epoch) => ({
    value: epoch,
    text: current != null && epoch === current && epoch !== summaryEpoch ? `${epoch} (current)` : String(epoch)
  }))
})

const myPoolsSummary = computed(() => leiosActivity.value?.summary?.myPools ?? null)
const allEndorsedEntriesCount = computed(() => displayedLeiosActivity.value?.recent?.length ?? 0)
const myEndorsedEntriesCount = computed(() =>
  (displayedLeiosActivity.value?.recent ?? []).filter((entry: LeiosActivityEntry) => entry.isMine).length
)
const myVotedEntriesCount = computed(() =>
  (displayedLeiosActivity.value?.recent ?? []).filter(
    (entry: LeiosActivityEntry) => (entry.myVotes?.votesCast ?? 0) > 0 || (entry.myVotes?.votesSkipped ?? 0) > 0
  ).length
)
const endorsedTabCount = computed(() => {
  const recent = leiosActivity.value?.recent ?? []
  const mineCount = recent.filter((entry: LeiosActivityEntry) => entry.isMine).length
  if (mineCount > 0) return mineCount
  const votedCount = recent.filter(
    (entry: LeiosActivityEntry) => (entry.myVotes?.votesCast ?? 0) > 0 || (entry.myVotes?.votesSkipped ?? 0) > 0
  ).length
  return votedCount > 0 ? votedCount : recent.length
})

const activeEndorsedSummary = computed(() => {
  const summary = displayedLeiosActivity.value?.summary
  if (!summary) return null
  return endorsedScope.value === 'mine' ? summary.myPools : summary.network
})

const myVotesSummaryDenominatorText = computed(() => {
  const votes = displayedMyVotes.value
  if (!votes) return ''
  const announced = displayedLeiosActivity.value?.summary?.network?.announcedEbs ?? 0
  if (announced >= votes.distinctEbsVoted && announced > 0) {
    return `${votes.distinctEbsVoted}/${announced} EBs`
  }
  return `${votes.distinctEbsVoted} EB${votes.distinctEbsVoted === 1 ? '' : 's'}`
})

const displayedEndorsedEntries = computed(() => {
  const entries = displayedLeiosActivity.value?.recent ?? []
  if (endorsedScope.value === 'mine') {
    return entries.filter((e: LeiosActivityEntry) => e.isMine)
  }
  if (endorsedScope.value === 'voted') {
    return entries.filter(
      (e: LeiosActivityEntry) => (e.myVotes?.votesCast ?? 0) > 0 || (e.myVotes?.votesSkipped ?? 0) > 0
    )
  }
  return entries
})

let lastEndorsedNetworkKey: string | null = leiosActivity.value?.networkKey ?? null

watch(
  [displayedLeiosActivity, () => leiosActivity.value?.networkKey ?? null],
  () => {
    const normalizedNetworkKey = leiosActivity.value?.networkKey ?? null
    if (normalizedNetworkKey !== lastEndorsedNetworkKey || leiosActivity.value == null) {
      lastEndorsedNetworkKey = normalizedNetworkKey
      userSelectedEndorsedScope.value = false
      if (endorsedEpoch.value != null) {
        endorsedEpoch.value = null
      }
    }
    if (!userSelectedEndorsedScope.value && displayedLeiosActivity.value != null) {
      if (myEndorsedEntriesCount.value > 0) {
        endorsedScope.value = 'mine'
      } else if (myVotedEntriesCount.value > 0) {
        endorsedScope.value = 'voted'
      } else if (allEndorsedEntriesCount.value > 0) {
        endorsedScope.value = 'all'
      } else {
        endorsedScope.value = 'mine'
      }
    }
  },
  { immediate: true }
)

watch(endorsedEpoch, (epoch) => {
  store.requestLeiosEpochActivity(epoch)
})

const fields = computed<TableFieldRaw<Block>[]>(() => {
  const cols: TableFieldRaw<Block>[] = [
    { key: 'num', label: '#', thClass: 'text-end', tdClass: 'text-end' },
    { key: 'status', label: 'Status' },
    { key: 'at', label: 'Timestamp' },
    { key: 'epoch', label: 'Epoch', thClass: 'text-end', tdClass: 'text-end' },
    { key: 'slotInEpoch', label: 'Slot', thClass: 'text-end', tdClass: 'text-end' },
    { key: 'slot', label: 'Full Slot', thClass: 'text-end', tdClass: 'text-end' },
    { key: 'pool', label: 'Stake Pool' }
  ]
  if (hasLeiosData.value) {
    cols.push({ key: 'leios', label: 'Leios' })
  }
  cols.push({
    key: 'hash',
    label: 'Block Hash',
    formatter: ({ value }) => (value ? String(value).replace(/"/g, '') : '')
  })
  return cols
})

const endorsedFields: TableFieldRaw<LeiosActivityEntry>[] = [
  { key: 'at', label: 'Timestamp' },
  { key: 'epoch', label: 'Epoch', thClass: 'text-end', tdClass: 'text-end' },
  { key: 'slot', label: 'Slot', thClass: 'text-end', tdClass: 'text-end' },
  { key: 'pool', label: 'Pool' },
  { key: 'outcome', label: 'Leios Role' },
  { key: 'myVotes', label: 'My Votes' },
  { key: 'payload', label: 'Endorsed Payload', thClass: 'text-end', tdClass: 'text-end' },
  { key: 'ebHash', label: 'EB Hash' },
  { key: 'blockHash', label: 'RB Hash' }
]

function formatEntryVoteLabel(votes: LeiosEntryVoteSummary): string {
  if (votes.seats.length > 1) return `Voted · ${votes.seats.length} seats`
  if (votes.votesCast > 1) return `Voted · ${votes.votesCast} votes`
  return 'Voted'
}

function formatEntryVoteTooltip(votes: LeiosEntryVoteSummary): string {
  const via = votes.nodeNames.length > 0 ? ` via ${votes.nodeNames.join(', ')}` : ''
  const seats = votes.seats.length > 0
    ? ` (seat${votes.seats.length === 1 ? '' : 's'} ${votes.seats.join(', ')})`
    : ''
  return `Voted${via}${seats}`
}

function formatEntrySkipTooltip(votes: LeiosEntryVoteSummary): string {
  const via = votes.nodeNames.length > 0 ? ` via ${votes.nodeNames.join(', ')}` : ''
  const reasons = votes.skipReasons.length > 0 ? `: ${votes.skipReasons.join(', ')}` : ''
  return `Skipped${via}${reasons}`
}

function selectTab(tab: BlocksViewTab) {
  activeTab.value = tab
  if (tab === 'endorsed') {
    if (endorsedEpoch.value != null) {
      store.requestLeiosEpochActivity(endorsedEpoch.value)
    } else if (!leiosActivity.value && !leiosActivityLoading.value) {
      store.requestLeiosActivity()
    }
  }
}

function onTabKeydown(event: KeyboardEvent) {
  const order: BlocksViewTab[] = ['schedule', 'endorsed']
  const currentIdx = order.indexOf(activeTab.value)
  let nextIdx = -1
  if (event.key === 'ArrowRight') nextIdx = (currentIdx + 1) % order.length
  else if (event.key === 'ArrowLeft') nextIdx = (currentIdx - 1 + order.length) % order.length
  else if (event.key === 'Home') nextIdx = 0
  else if (event.key === 'End') nextIdx = order.length - 1
  if (nextIdx >= 0) {
    event.preventDefault()
    const targetRef = nextIdx === 0 ? scheduleTabRef.value : endorsedTabRef.value
    targetRef?.focus()
  }
}

function ebStatusLabel(status?: string | null): string {
  switch (status) {
    case 'certified': return 'EB Certified'
    case 'uncertified': return 'EB Uncertified'
    default: return 'EB Pending'
  }
}

function ebStatusBadgeClass(status?: string | null): string {
  switch (status) {
    case 'certified': return 'jm-block-status-inline jm-text-emerald'
    case 'uncertified': return 'jm-pill jm-pill-amber'
    default: return 'jm-block-status-inline text-secondary'
  }
}

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

const epochOptions = computed(() => store.epochSelectOptions)
const coreNodeOptions = computed(() => store.coreNodeSelectOptions)

const cardanoscanBaseUrl = computed<string | null>(() => {
  const defaultNode = store.nodes.find((n) => n.isDefault && !n.isDeleted) ?? store.nodes.find((n) => !n.isDeleted)
  const networkKey =
    (defaultNode?.id != null ? store.nodeIndexStatus[defaultNode.id]?.readState?.networkKey : null) ??
    store.walletNetworkKey ??
    store.chainReadState?.networkKey ??
    Object.keys(store.networkReadStates)[0] ??
    null
  if (networkKey) {
    const magic = networkKey.split(':')[0]
    if (magic === '764824073') return 'https://cardanoscan.io'
    if (magic === '2') return 'https://preview.cardanoscan.io'
    if (magic === '1') return 'https://preprod.cardanoscan.io'
    return null
  }
  const shelleyFile = defaultNode?.genesisShelleyFileId != null
    ? store.files.find((f) => f.id === defaultNode.genesisShelleyFileId)
    : null
  const filename = typeof shelleyFile?.name === 'string' ? shelleyFile.name.toLowerCase() : ''
  if (filename.includes('preview')) return 'https://preview.cardanoscan.io'
  if (filename.includes('preprod')) return 'https://preprod.cardanoscan.io'
  if (filename.includes('mainnet')) return 'https://cardanoscan.io'
  return null
})

function blockExplorerUrl(hash: string): string | null {
  const base = cardanoscanBaseUrl.value
  return base ? `${base}/block/${encodeURIComponent(hash)}` : null
}

const filteredBlocks = computed(() => {
  const targetEpoch = selectedEpoch.value ?? liveEpoch.value
  return blocks.value.filter((block: Block) => {
    const matchPool = selectedPool.value == null || block.pool === selectedPool.value
    const matchEpoch = targetEpoch == null || block.epoch === targetEpoch
    return matchPool && matchEpoch
  })
})

const totalRows = computed(() => filteredBlocks.value.length)
const pendingRows = computed(() => filteredBlocks.value.filter((b: Block) => b.status === 'pending').length)
const forgedRows = computed(() => filteredBlocks.value.filter((b: Block) => b.status === 'forged').length)
const orphanedRows = computed(() => filteredBlocks.value.filter((b: Block) => b.status === 'orphaned').length)
const completedRows = computed(() => filteredBlocks.value.filter((b: Block) => b.status === 'completed').length)
const missedRows = computed(() => filteredBlocks.value.filter((b: Block) => {
  const status = b.status ?? ''
  return status === 'missed' || !['pending', 'forged', 'orphaned', 'completed'].includes(status)
}).length)

const finalizedRows = computed(() => totalRows.value - pendingRows.value)
const successRate = computed(() =>
  finalizedRows.value > 0 ? ((forgedRows.value + completedRows.value) / finalizedRows.value) * 100 : 0
)

const displayedBlocks = computed(() => {
  if (statusFilter.value === 'all') return filteredBlocks.value
  if (statusFilter.value === 'missed') {
    return filteredBlocks.value.filter((b: Block) => {
      const s = b.status ?? ''
      return s === 'missed' || !['pending', 'forged', 'orphaned', 'completed'].includes(s)
    })
  }
  return filteredBlocks.value.filter((b: Block) => b.status === statusFilter.value)
})

const statusTabs = computed(() => [
  { key: 'all' as const, label: 'All', count: totalRows.value, countClass: 'opacity-75' },
  { key: 'pending' as const, label: 'Pending', count: pendingRows.value, countClass: 'opacity-75' },
  { key: 'completed' as const, label: 'Completed', count: completedRows.value, countClass: 'jm-text-cyan' },
  { key: 'forged' as const, label: 'Forged', count: forgedRows.value, countClass: 'jm-text-emerald' },
  { key: 'orphaned' as const, label: 'Orphaned', count: orphanedRows.value, countClass: 'jm-text-amber' },
  { key: 'missed' as const, label: 'Missed', count: missedRows.value, countClass: 'jm-text-rose' }
])

function pct(count: number): string {
  return totalRows.value > 0 ? `${(count / totalRows.value) * 100}%` : '0%'
}

function showLeaderLogsModal() {
  resetScheduleModal()
  showLeaderLogs.value = true
}

function clearScheduleAuthError() {
  scheduleAuthError.value = null
  scheduleAuthErrorKind.value = null
}

function clearScheduleValidationError() {
  if (scheduleAuthErrorKind.value === 'validation') {
    clearScheduleAuthError()
  }
}

function resetScheduleModal() {
  scheduleStep.value = 1
  scheduleBusy.value = false
  clearScheduleAuthError()
  pendingScheduleTarget.value = ''
  pendingScheduleSummary.value = ''
}

function advanceToScheduleAuth() {
  const poolNames = coreNodeOptions.value
    .map(opt => String((opt as { text?: string }).text ?? '').trim())
    .filter(Boolean)
  pendingScheduleTarget.value = poolNames.length > 0 ? poolNames.join(', ') : 'All Stake Pools'
  const requestType = formLeaderLogs.value.requestType
  const isFuture = requestType === 'futureEpoch'
  const epochDesc = isFuture
    ? `Future epoch${liveEpoch.value != null ? ` (${liveEpoch.value + 1})` : ''}`
    : `Current epoch${liveEpoch.value != null ? ` (${liveEpoch.value})` : ''}`
  const poolCountDesc = poolNames.length > 0
    ? `${poolNames.length} stake pool${poolNames.length === 1 ? '' : 's'}`
    : 'active stake pools'
  pendingScheduleSummary.value = `${epochDesc} VRF slot schedule (${poolCountDesc})`
  clearScheduleAuthError()
  scheduleStep.value = 2
}

async function submitInlineScheduleAuth(rawPassword: string) {
  if (scheduleBusy.value) return
  if (rawPassword.trim().length === 0) {
    scheduleAuthErrorKind.value = 'validation'
    scheduleAuthError.value = 'Enter your spending password to continue.'
    authStepRef.value?.focusInput()
    return
  }

  scheduleBusy.value = true
  clearScheduleAuthError()
  try {
    await store.requestLeaderLogs({
      requestType: formLeaderLogs.value.requestType,
      spendingPassword: rawPassword
    })
    showLeaderLogs.value = false
    resetScheduleModal()
  } catch (error) {
    const classified = classifyAuthorizationError(error, '')
    scheduleAuthErrorKind.value = classified.kind
    scheduleAuthError.value = classified.message
    authStepRef.value?.focusInput()
  } finally {
    scheduleBusy.value = false
  }
}

function isStatusException(value: string): boolean {
  return value === 'orphaned' || value === 'missed' || !['pending', 'forged', 'completed'].includes(value)
}

function blockExceptionPillClass(value: string): string {
  return value === 'orphaned' ? 'jm-pill-amber' : 'jm-pill-rose'
}

function blockStatusTextClass(value: string): string {
  switch (value) {
    case 'forged': return 'jm-text-emerald'
    case 'completed': return 'jm-text-cyan'
    default: return 'text-secondary'
  }
}

function blockIcon(value: string): [string, string] {
  switch (value) {
    case 'pending': return ['fas', 'clock']
    case 'forged': return ['fas', 'hammer']
    case 'orphaned': return ['fas', 'ghost']
    case 'completed': return ['fas', 'cube']
    case 'missed':
    default: return ['fas', 'dumpster-fire']
  }
}

onMounted(() => {
  store.requestBlocks()
  store.requestNodes()
  if (!leiosActivity.value && !leiosActivityLoading.value) {
    store.requestLeiosActivity()
  }
})

onUnmounted(() => {
  resetScheduleModal()
  store.requestLeiosEpochActivity(null)
})
</script>

<style scoped>
.jm-blocks-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 1rem;
  margin-block-end: 1rem;
  flex-wrap: wrap;
}

.jm-blocks-selects {
  display: flex;
  align-items: center;
  gap: 1rem;
  flex-wrap: wrap;
}

.jm-inline-field {
  display: inline-flex;
  align-items: center;
  gap: 0.5rem;
}

.jm-inline-label {
  font-size: 0.8rem;
  font-weight: 600;
  color: var(--jm-text-secondary);
  white-space: nowrap;
  margin: 0;
}

.jm-inline-select {
  width: auto;
  min-width: 130px;
}

.jm-blocks-summary {
  display: flex;
  align-items: center;
  gap: 0.75rem;
}

.jm-dist-bar {
  width: 120px;
  height: 8px;
  border-radius: var(--jm-radius-pill);
  overflow: hidden;
  display: flex;
  gap: 2px;
  background: var(--jm-bg-input);
}

.jm-block-status-inline {
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
  font-size: 0.84rem;
  font-weight: 500;
  white-space: nowrap;
}

.jm-leios-tablist {
  display: flex;
  align-items: center;
  gap: 0.25rem;
  border-bottom: 1px solid var(--jm-border-subtle);
  margin-block-end: 1rem;
  overflow-x: auto;
}

.jm-leios-tab {
  position: relative;
  flex: none;
  background: transparent;
  border: 0;
  padding: 0.55rem 0.9rem;
  color: var(--jm-text-secondary);
  font-size: 0.86rem;
  font-weight: 600;
  cursor: pointer;
}

.jm-leios-tab:hover {
  color: var(--jm-text-primary);
}

.jm-leios-tab[aria-selected="true"] {
  color: var(--jm-text-primary);
}

.jm-leios-tab[aria-selected="true"]::after {
  content: "";
  position: absolute;
  inset: auto 0 0;
  border-block-end: 2px solid var(--jm-cyan);
}

.jm-leios-cell {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  flex-wrap: wrap;
}

.jm-leios-summary-strip {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  flex-wrap: wrap;
}

.jm-leios-votes-summary {
  display: inline-flex;
  align-items: center;
  gap: 0.25rem;
  padding-inline-start: 0.75rem;
  border-inline-start: 1px solid var(--jm-border-subtle);
}

.jm-leios-readiness-strip {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  flex-wrap: wrap;
  padding: 0.55rem 0.85rem;
  margin-block-end: 1rem;
  border: 1px solid var(--jm-border-subtle);
  border-radius: var(--jm-radius-md, 0.5rem);
  background: var(--jm-bg-surface);
}
</style>
