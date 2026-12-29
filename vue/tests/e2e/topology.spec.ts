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
})
