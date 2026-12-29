import { test, expect, VALID_SPENDING_PASSWORD } from './fixtures/mockJorManager'

test.describe('Node Topology Graph and Live Reload', () => {
  test('renders topology graph, edits peers, saves with spending password, and reloads topology', async ({
    page,
    jormanager
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto('/topology')

    // Graph canvas & managed nodes render
    await expect(page.getByRole('heading', { name: 'Topology', exact: true })).toBeVisible()
    await expect(page.getByTestId('topology-node-card-101')).toBeVisible()
    await expect(page.getByTestId('topology-node-card-103')).toBeVisible()
    await expect(page.getByText('Stake Pool: tickr-pool-2')).toBeVisible()
    await expect(page.getByText('backbone.cardano.iog.io:3001')).toBeVisible()

    // Inspector shows selected node and read-only peerSnapshotFile
    await expect(page.getByTestId('topology-inspector')).toContainText('tickr-core-1')
    await expect(page.getByTestId('topology-inspector')).toContainText('topology.json')
    const snapshotInput = page.getByTestId('topology-peer-snapshot-input')
    await expect(snapshotInput).toBeDisabled()
    await expect(snapshotInput).toHaveValue('/opt/cardano/cnode/peer-snapshot.json')

    // Add an external peer to tickr-relay-1 and verify URL syncs selected nodeId
    await page.getByTestId('topology-node-card-103').click()
    await expect(page).toHaveURL(/nodeId=103/)
    await expect(page.getByTestId('topology-inspector')).toContainText('tickr-relay-1')

    await page.getByTestId('topology-external-peer-btn').click()
    await page.getByTestId('external-peer-address-input').fill('relays-new.cardano-mainnet.iohk.io')
    await page.getByTestId('external-peer-port-input').fill('3001')
    await page.getByTestId('confirm-external-peer-btn').click()

    // View JSON & diff modal reflects added peer
    await page.getByTestId('topology-view-json-btn').click()
    await expect(page.getByTestId('topology-json-preview')).toContainText(
      'relays-new.cardano-mainnet.iohk.io'
    )
    await page.getByRole('button', { name: 'Diff vs Remote' }).click()
    await expect(page.getByTestId('topology-json-diff')).toContainText(
      'relays-new.cardano-mainnet.iohk.io'
    )
    await page.getByRole('button', { name: 'Close' }).last().click()

    // Save Topology triggers Spending Password confirmation modal
    await page.getByTestId('topology-save-btn').click()
    const spModal = page.locator('#modal-spending-password-confirm')
    await expect(spModal).toBeVisible()
    await spModal.locator('#spending-password-input').fill(VALID_SPENDING_PASSWORD)
    await spModal.locator('#modal-confirm').click()

    // Wait for save frame and verify Pending reload status & Reload topology (1)
    const saveFrame = await jormanager.waitForSend('/jormanager/topology/save')
    expect((saveFrame.parsedBody as { nodeId: number }).nodeId).toBe(103)
    await expect(spModal).toBeHidden()
    await expect(page.getByTestId('topology-apply-changes-btn')).toContainText('Reload topology (1)')
    await expect(page.getByTestId('topology-node-card-103')).toContainText('Pending Reload')

    // Dismiss toast if visible so header CTA is unobstructed
    const toastClose = page.locator('.toast .btn-close').first()
    if (await toastClose.isVisible().catch(() => false)) {
      await toastClose.click()
    }
    await page.waitForTimeout(250)

    // Reload topology requires spending password and clears Pending reload badge
    await page.getByTestId('topology-apply-changes-btn').click()
    await expect(spModal).toBeVisible()
    await spModal.locator('#spending-password-input').fill(VALID_SPENDING_PASSWORD)
    await spModal.locator('#modal-confirm').click()

    const applyFrame = await jormanager.waitForSend('/jormanager/topology/apply')
    expect((applyFrame.parsedBody as { nodeIds: number[] }).nodeIds).toEqual([103])
    await expect(page.getByTestId('topology-apply-changes-btn')).toHaveText('Reload topology')
    await expect(page.getByTestId('topology-node-card-103')).not.toContainText('Pending Reload')
  })

  test('resolves co-located loopback & LAN links without bogus external cards and clears deduplicated relay drift via 1-click alias mapping', async ({
    page,
    jormanager
  }) => {
    jormanager.setState({
      topologySnapshots: [
        {
          nodeId: 201,
          nodeName: 'bcsh',
          nodeType: 'core',
          hostId: 10,
          hostname: 'handy',
          listen: '0.0.0.0',
          port: 5050,
          publicAddress: null,
          publicPort: null,
          color: '#38bdf8',
          source: 'remote',
          error: null,
          remoteTopologyJson: JSON.stringify(
            {
              bootstrapPeers: null,
              localRoots: [
                {
                  accessPoints: [
                    { address: '127.0.0.1', port: 5000 },
                    { address: '127.0.0.1', port: 5001 }
                  ],
                  advertise: false,
                  valency: 2
                }
              ],
              publicRoots: [],
              useLedgerAfterSlot: -1
            },
            null,
            2
          ),
          dbTopologyJson: null,
          configPeerSharing: false,
          peerSnapshotPresent: false,
          peerSnapshotFile: null,
          dbHashMismatch: false,
          dirty: false,
          childPools: [
            { id: 301, name: 'bcsh0', poolId: 'p0', relays: [] },
            { id: 302, name: 'bcsh1', poolId: 'p1', relays: [] },
            { id: 303, name: 'bcsh2', poolId: 'p2', relays: [] },
            { id: 304, name: 'bcsh4', poolId: 'p4', relays: [] }
          ],
          relayDrift: [
            {
              poolName: 'bcsh0',
              poolNames: ['bcsh0', 'bcsh1', 'bcsh4'],
              addr: 'relay0.bluecheesestakehouse.com',
              port: 5000,
              suggestedNodeId: 202,
              suggestedNodeName: 'relay0'
            },
            {
              poolName: 'bcsh2',
              poolNames: ['bcsh2'],
              addr: 'relay1.bluecheesestakehouse.com',
              port: 5001,
              suggestedNodeId: 203,
              suggestedNodeName: 'relay1'
            }
          ]
        },
        {
          nodeId: 202,
          nodeName: 'relay0',
          nodeType: 'relay',
          hostId: 10,
          hostname: 'handy',
          listen: '0.0.0.0',
          port: 5000,
          publicAddress: null,
          publicPort: null,
          color: '#ef4444',
          source: 'remote',
          error: null,
          remoteTopologyJson: JSON.stringify(
            {
              bootstrapPeers: [{ address: 'backbone.cardano.iog.io', port: 3001 }],
              localRoots: [
                {
                  accessPoints: [
                    { address: '127.0.0.1', port: 5050 },
                    { address: '127.0.0.1', port: 5001 }
                  ],
                  advertise: false,
                  valency: 2
                }
              ],
              publicRoots: [],
              useLedgerAfterSlot: 128908821
            },
            null,
            2
          ),
          dbTopologyJson: null,
          configPeerSharing: true,
          peerSnapshotPresent: true,
          peerSnapshotFile: 'peer-snapshot.json',
          dbHashMismatch: false,
          dirty: false,
          childPools: [],
          relayDrift: []
        },
        {
          nodeId: 203,
          nodeName: 'relay1',
          nodeType: 'relay',
          hostId: 10,
          hostname: 'handy',
          listen: '0.0.0.0',
          port: 5001,
          publicAddress: null,
          publicPort: null,
          color: '#ef4444',
          source: 'remote',
          error: null,
          remoteTopologyJson: JSON.stringify(
            {
              bootstrapPeers: [{ address: 'backbone.cardano.iog.io', port: 3001 }],
              localRoots: [
                {
                  accessPoints: [
                    { address: '127.0.0.1', port: 5050 },
                    { address: '127.0.0.1', port: 5000 }
                  ],
                  advertise: false,
                  valency: 2
                }
              ],
              publicRoots: [],
              useLedgerAfterSlot: 128908821
            },
            null,
            2
          ),
          dbTopologyJson: null,
          configPeerSharing: true,
          peerSnapshotPresent: true,
          peerSnapshotFile: 'peer-snapshot.json',
          dbHashMismatch: false,
          dirty: false,
          childPools: [],
          relayDrift: []
        },
        {
          nodeId: 204,
          nodeName: 'local',
          nodeType: 'relay',
          hostId: 11,
          hostname: 'brainy',
          listen: '0.0.0.0',
          port: 6000,
          publicAddress: null,
          publicPort: null,
          color: '#f59e0b',
          source: 'remote',
          error: null,
          remoteTopologyJson: JSON.stringify(
            {
              bootstrapPeers: [{ address: 'backbone.cardano.iog.io', port: 3001 }],
              localRoots: [
                {
                  accessPoints: [{ address: 'handy.lan', port: 5000 }],
                  advertise: false,
                  valency: 1
                }
              ],
              publicRoots: [],
              useLedgerAfterSlot: 128908821
            },
            null,
            2
          ),
          dbTopologyJson: null,
          configPeerSharing: true,
          peerSnapshotPresent: true,
          peerSnapshotFile: 'peer-snapshot.json',
          dbHashMismatch: false,
          dirty: false,
          childPools: [],
          relayDrift: []
        }
      ]
    })

    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto('/topology')

    // All managed nodes render with compact multi-pool chips on bcsh
    await expect(page.getByTestId('topology-node-card-201')).toContainText('Stake Pools (4)')
    await expect(page.getByTestId('topology-node-card-202')).toBeVisible()
    await expect(page.getByTestId('topology-node-card-204')).toBeVisible()

    // Only 1 real external peer group (BOOTSTRAP PEERS) — 127.0.0.1 and handy.lan resolved as managed links!
    const externalCards = page.locator('[data-testid^="topology-external-card-"]')
    await expect(externalCards).toHaveCount(1)
    await expect(externalCards.first()).toContainText('backbone.cardano.iog.io:3001')

    // Canvas filter pills work
    await expect(page.getByTestId('topology-filter-focus')).toContainText('Focus selected')
    await expect(page.getByTestId('topology-filter-mesh')).toContainText('Relay mesh (2)')
    await page.getByTestId('topology-filter-mesh').click()
    await expect(page.getByTestId('topology-filter-mesh')).toHaveAttribute('aria-pressed', 'false')

    // Deduplicated drift warning displays with Map all suggested (2)
    const driftWarning = page.getByTestId('topology-relay-drift-warning')
    await expect(driftWarning).toContainText('Registered relay drift (2)')
    await expect(driftWarning).toContainText('3 pools: bcsh0, bcsh1, bcsh4')
    await expect(page.getByTestId('topology-map-all-drift-btn')).toBeVisible()

    // Click Map all suggested (2) -> updates aliases and clears Relay Drift cleanly
    await page.getByTestId('topology-map-all-drift-btn').click()
    await expect(driftWarning).toBeHidden()
    await expect(page.getByTestId('topology-node-card-202')).toContainText(
      'relay0.bluecheesestakehouse.com:5000'
    )
  })
})
