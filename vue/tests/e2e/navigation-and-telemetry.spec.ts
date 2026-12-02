import { test, expect } from './fixtures/mockJorManager'

test.describe('Mission Control WebSocket handshake, telemetry, and navigation', () => {
  test('completes SockJS/STOMP handshake, renders Dashboard telemetry, and navigates all Mission Control views', async ({
    page,
    jormanager
  }) => {
    await page.goto('/')

    // Verify initial STOMP bootstrap queries were dispatched after SUBSCRIBE
    await jormanager.waitForSend('/jormanager/version')
    await jormanager.waitForSend('/jormanager/hosts')
    await jormanager.waitForSend('/jormanager/nodes')
    await jormanager.waitForSend('/jormanager/blocks')
    await jormanager.waitForSend('/jormanager/wallet')

    // Connection banner disappears once STOMP connection is established
    await expect(page.locator('.jm-conn-banner')).toHaveCount(0)

    // Header shell renders brand, version pill, primary nav, and mismatch alert badge
    const header = page.locator('#header')
    await expect(header.locator('.jm-brand-name')).toHaveText('JorManager')
    await expect(header.locator('.jm-version-pill')).toHaveText('11.4.0')
    await expect(
      header.getByRole('link', { name: /Hosts/ })
    ).toContainText('1')

    // Dashboard view renders Mission Control heading and live STOMP telemetry
    await expect(page.getByRole('heading', { name: 'Mission Control' })).toBeVisible()
    await expect(page.locator('.jm-epoch-number')).toHaveText('524')
    await expect(page.locator('.jm-epoch-pct')).toHaveText('50.0%')
    await expect(page.locator('.jm-epoch-slot')).toContainText('216,000')

    // Fleet KPI cards reflect mocked nodes and nodestats
    await expect(page.locator('.jm-kpi-grid')).toContainText('3')
    await expect(page.locator('.jm-kpi-grid')).toContainText('2 Core/Pool')
    await expect(page.locator('.jm-kpi-grid')).toContainText('1 Relay')
    await expect(page.locator('.jm-kpi-grid')).toContainText('11,420,855')
    await expect(page.locator('.jm-kpi-grid')).toContainText('Nodes in sync')
    await expect(page.locator('.jm-kpi-grid')).toContainText('51.0')
    await expect(page.locator('.jm-kpi-grid')).toContainText('All Keys Healthy')
    await expect(page.locator('.jm-kpi-grid')).toContainText('42')

    // Navigate to Hosts view
    await header.getByRole('link', { name: /Hosts/ }).click()
    await expect(page).toHaveURL(/\/hosts$/)
    await expect(page.getByRole('heading', { name: 'Hosts', exact: true })).toBeVisible()
    await expect(header.locator('.jm-mini-epoch')).toContainText('Ep 524')
    await expect(page.getByTestId('host-key-mismatch-banner')).toBeVisible()
    await expect(page.getByTestId('host-row-1')).toContainText('core-local')
    await expect(page.getByTestId('host-row-2')).toContainText('relay-eu-1.stakepool.io')

    // Navigate to Nodes view
    await header.getByRole('link', { name: 'Nodes' }).click()
    await expect(page).toHaveURL(/\/nodes$/)
    await expect(page.getByRole('heading', { name: 'Nodes & Pools' })).toBeVisible()
    await expect(page.getByRole('region', { name: 'Cardano Nodes' })).toContainText('tickr-core-1')
    await expect(page.getByRole('region', { name: 'Cardano Nodes' })).toContainText('tickr-pool-2')
    await expect(page.getByRole('region', { name: 'Cardano Nodes' })).toContainText('tickr-relay-1')

    // Navigate to Blocks view
    await header.getByRole('link', { name: 'Blocks' }).click()
    await expect(page).toHaveURL(/\/blocks$/)
    await expect(page.getByRole('heading', { name: 'Block Production' })).toBeVisible()
    await expect(page.getByRole('region', { name: 'Block Production Schedule' })).toContainText(
      'tickr-core-1'
    )
    await expect(page.locator('body')).toContainText('100.0% Success (2/2 finalized)')

    // Navigate to Wallet view
    await header.getByRole('link', { name: 'Wallet' }).click()
    await expect(page).toHaveURL(/\/wallet$/)
    await expect(page.getByRole('heading', { name: 'Wallet & Treasury' })).toBeVisible()
    await expect(page.locator('.jm-summary-grid-4')).toContainText('₳250,125.500000')
    await expect(page.locator('.jm-summary-grid-4')).toContainText('₳42.750000')
    await expect(page.getByRole('region', { name: 'Wallet Entries' })).toContainText('pool_fees')
    await expect(page.getByRole('region', { name: 'Wallet Entries' })).toContainText('HOSKY')
  })

  test('supports direct deep-link SPA routing and shows connection status banner when WebSocket drops', async ({
    page,
    jormanager
  }) => {
    await page.goto('/nodes')
    await expect(page.getByRole('heading', { name: 'Nodes & Pools' })).toBeVisible()
    await expect(page.getByRole('button', { name: 'Core (1)' })).toBeVisible()

    // Filter nodes by Relay role
    await page.getByRole('button', { name: 'Relay (1)' }).click()
    const nodesTable = page.getByRole('region', { name: 'Cardano Nodes' })
    await expect(nodesTable).toContainText('tickr-relay-1')
    await expect(nodesTable).not.toContainText('tickr-core-1')

    // Simulate WebSocket drop and verify ConnectionStatusBanner appears cleanly
    jormanager.closeActiveWebSocket()
    const banner = page.locator('.jm-conn-banner')
    await expect(banner).toBeVisible()
    await expect(banner).toContainText(/Connection lost\.|Reconnecting…/)
    await expect(banner.getByRole('button', { name: 'Reconnect now' })).toBeVisible()
  })
})
