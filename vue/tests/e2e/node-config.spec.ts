import { test, expect, VALID_SPENDING_PASSWORD } from './fixtures/mockJorManager'

test.describe('Node Config Modify & Upgrade Workbench', () => {
  test('upgrades a relay legacy config, blocks until unmapped key is resolved, authorizes with spending password, and marks Pending Restart', async ({
    page,
    jormanager
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto('/nodes')

    // Open overflow menu on relay row (node 103) and launch Modify / Upgrade config
    await page.getByTestId('node-actions-menu-103').locator('button').first().click()
    await page.getByTestId('node-config-menu-item-103').click()

    // Upgrade banner and blocking unresolved key appear
    await expect(page.getByTestId('node-config-upgrade-banner')).toBeVisible()
    await expect(page.getByTestId('unresolved-migration-section')).toBeVisible()
    await expect(page.getByTestId('node-config-valid-badge')).toContainText('Schema Valid')

    // Review & Save stays disabled while unresolved key is pending
    const reviewBtn = page.getByTestId('review-save-config-btn')
    await expect(reviewBtn).toBeDisabled()

    // Drop the unmapped legacy key -> unlocks Review & Save
    await page.getByTestId('resolve-drop-unresolved-CustomLegacyFlag').click()
    await expect(reviewBtn).toBeEnabled()

    // Switch to Settings Editor and verify ConsensusMode & Snapshot Interval controls are live
    await page.getByTestId('tab-settings').click()
    await expect(page.getByTestId('editor-snapshot-interval')).toHaveValue('4320')

    // Proceed to Step 2 and authorize with spending password
    await reviewBtn.click()
    const spStep = page.getByTestId('spending-password-step')
    await expect(spStep).toBeVisible()
    await spStep.locator('input[type="password"]').fill(VALID_SPENDING_PASSWORD)
    await spStep.locator('#modal-confirm').click()

    const applyFrame = await jormanager.waitForSend('/jormanager/node/config/apply')
    expect((applyFrame.parsedBody as { nodeId: number }).nodeId).toBe(103)

    // Modal closes cleanly after save and relay row displays Pending Restart pill
    await expect(spStep).toBeHidden()
    await expect(page.getByTestId('pending-restart-pill-103')).toBeVisible()
  })
})
