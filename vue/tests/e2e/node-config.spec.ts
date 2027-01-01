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

  test('schema-driven settings editor searches omitted options, shows (i) popover, closes it on Esc without closing modal, overrides, and resets', async ({
    page,
    jormanager
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto('/nodes')

    await page.getByTestId('node-actions-menu-103').locator('button').first().click()
    await page.getByTestId('node-config-menu-item-103').click()
    await jormanager.waitForSend('/jormanager/node/config/inspect')
    await expect(page.getByTestId('node-config-upgrade-banner')).toBeVisible()

    // Switch to Settings Editor (opens on Common SPO by default)
    await page.getByTestId('tab-settings').click()
    await expect(page.getByTestId('schema-settings-editor')).toBeVisible()
    await expect(page.getByTestId('editor-snapshot-interval')).toHaveValue('4320')

    // Search for an omitted option (ChainSyncIdleTimeout)
    await page.getByTestId('settings-search-input').fill('ChainSyncIdleTimeout')
    const infoBtn = page.getByTestId('field-info-btn-Network.ChainSyncIdleTimeout')
    await expect(infoBtn).toBeVisible()

    // Click (i) to open plain-English help popover
    await infoBtn.click()
    const popover = page.getByTestId('field-info-popover-Network.ChainSyncIdleTimeout')
    await expect(popover).toBeVisible()
    await expect(popover).toContainText('ChainSync Idle Timeout')

    // Pressing Escape dismisses ONLY the popover (modal stays open!)
    await page.keyboard.press('Escape')
    await expect(popover).toBeHidden()
    await expect(page.getByTestId('schema-settings-editor')).toBeVisible()

    // Override ChainSyncIdleTimeout, verify live JSON updates, then Reset back to node default
    const fieldInput = page.getByTestId('field-row-Network.ChainSyncIdleTimeout').locator('input')
    await fieldInput.fill('4000')
    await page.getByTestId('tab-json').click()
    await expect(page.getByTestId('node-config-json-textarea')).toHaveValue(/"ChainSyncIdleTimeout": 4000/)

    await page.getByTestId('tab-settings').click()
    await page.getByTestId('field-reset-btn-Network.ChainSyncIdleTimeout').click()
    await page.getByTestId('tab-json').click()
    await expect(page.getByTestId('node-config-json-textarea')).not.toHaveValue(/ChainSyncIdleTimeout/)
  })
})
