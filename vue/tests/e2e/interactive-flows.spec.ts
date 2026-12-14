import { test, expect, VALID_SPENDING_PASSWORD } from './fixtures/mockJorManager'

test.describe('Interactive Mission Control modals, wizards, and spending-password flows', () => {
  test('inspects host diagnostics and adds a new remote host via AddEditHostModal', async ({
    page,
    jormanager
  }) => {
    await page.goto('/hosts')
    await expect(page.getByRole('heading', { name: 'Hosts', exact: true })).toBeVisible()

    // Select healthy remote host row and verify 5/5 required preflight capabilities in diagnostics panel
    await page.getByTestId('host-row-2').click()
    const diagnostics = page.getByTestId('host-diagnostics-panel')
    await expect(diagnostics).toContainText('relay-eu-1.stakepool.io')
    await expect(diagnostics.getByTestId('diagnostics-capabilities-section')).toContainText(
      '5 / 5 Passed'
    )
    await expect(diagnostics.getByTestId('diagnostics-sudo-value')).toHaveText('Ready (sudo -n)')

    // Open Add Host modal and provision a new remote relay host
    await page.getByTestId('add-host-btn').click()
    const modal = page.locator('#modal-edit-host')
    await expect(modal).toBeVisible()
    await expect(modal).toContainText('Add Host')

    await modal.locator('#hostname-input').fill('relay-us-west.stakepool.io')
    await modal.locator('#ssh-user-input').fill('cardano')
    await modal.locator('#ssh-port-input').fill('2200')
    await modal.locator('#ssh-key-input').fill('/home/cardano/.ssh/id_ed25519')
    await modal.locator('#cardano-cli-input').fill('/usr/local/bin/cardano-cli')
    await modal.locator('#cardano-node-input').fill('/usr/local/bin/cardano-node')
    await modal.locator('#node-home-path-input').fill('/opt/cardano/cnode')

    const addHostSent = jormanager.waitForSend('/jormanager/addhost')
    await modal.getByRole('button', { name: 'Validate & Save' }).click()

    const sentFrame = await addHostSent
    expect(sentFrame.parsedBody).toMatchObject({
      type: 'remote',
      hostname: 'relay-us-west.stakepool.io',
      sshUser: 'cardano',
      sshPort: 2200
    })

    // Modal closes on success toast and new host row renders in inventory
    await expect(page.locator('.jm-toast-success')).toContainText('Host Saved')
    await expect(page.locator('.jm-hosts-table')).toContainText('relay-us-west.stakepool.io')
  })

  test('validates spending-password confirmation errors and authorizes Leader Logs on Blocks view', async ({
    page,
    jormanager
  }) => {
    await page.goto('/blocks')
    await expect(page.getByRole('heading', { name: 'Block Production' })).toBeVisible()

    // Filter blocks table using interactive status KPI cards
    const filterGroup = page.getByRole('group', { name: 'Filter blocks by status' })
    await filterGroup.getByRole('button', { name: /Forged/ }).click()
    const scheduleRegion = page.getByRole('region', { name: 'Block Production Schedule' })
    await expect(scheduleRegion).toContainText('fedcba98…')
    await expect(scheduleRegion).not.toContainText('89abcdef…')

    // Reset filter back to Total
    await filterGroup.getByRole('button', { name: /Total/ }).click()
    await expect(scheduleRegion).toContainText('89abcdef…')

    // Open Leader Logs modal, choose Future Epoch, and submit to trigger SpendingPasswordConfirmModal
    await page.getByRole('button', { name: 'Leader Logs' }).click()
    const leaderLogsModal = page.locator('#modal-leader-logs')
    await expect(leaderLogsModal).toBeVisible()
    await leaderLogsModal.getByText('Future Epoch').click()
    await leaderLogsModal.getByRole('button', { name: 'OK' }).click()

    const spModal = page.locator('#modal-spending-password-confirm')
    await expect(spModal).toBeVisible()
    await expect(spModal.getByTestId('spending-password-action')).toHaveText(
      'Calculate Leader Logs'
    )
    await expect(spModal.getByTestId('spending-password-detail')).toContainText(
      'Future epoch (525) VRF slot schedule'
    )

    // 1. Empty password validation error
    await spModal.locator('#modal-confirm').click()
    await expect(spModal.getByTestId('spending-password-error')).toContainText(
      'Enter your spending password to continue.'
    )

    // 2. Wrong password server error keeps modal open with inline danger alert
    await spModal.locator('#spending-password-input').fill('wrong-passphrase')
    await spModal.locator('#modal-confirm').click()
    await expect(spModal.getByTestId('spending-password-error')).toContainText(
      'Invalid spending password!'
    )

    // 3. Valid spending password authorizes STOMP request and closes both modals
    const leaderLogsSent = jormanager.waitForSend(
      '/jormanager/leaderlogs',
      (frame) =>
        Boolean(
          frame.parsedBody &&
            typeof frame.parsedBody === 'object' &&
            (frame.parsedBody as { spendingPassword?: string }).spendingPassword ===
              VALID_SPENDING_PASSWORD
        )
    )
    await spModal.locator('#spending-password-input').fill(VALID_SPENDING_PASSWORD)
    await spModal.locator('#modal-confirm').click()

    const authorizedFrame = await leaderLogsSent
    expect(authorizedFrame.parsedBody).toEqual({
      requestType: 'futureEpoch',
      spendingPassword: VALID_SPENDING_PASSWORD
    })

    await expect(spModal).toBeHidden()
    await expect(leaderLogsModal).toBeHidden()
    await expect(page.locator('.jm-toast-success')).toContainText('Leader Logs')
  })

  test('creates a generated-key wallet entry via wizard and plans UTxO defragmentation fees', async ({
    page,
    jormanager
  }) => {
    await page.goto('/wallet')
    await expect(page.getByRole('heading', { name: 'Wallet & Treasury' })).toBeVisible()

    // Open Defragment UTxOs modal on multi-UTxO payment wallet and verify STOMP fee plan
    await page.getByTestId('defragment-utxos-btn').click()
    const sendModal = page.locator('#modal-send-ada')
    await expect(sendModal).toBeVisible()
    await expect(sendModal.getByTestId('tx-plan-summary')).toContainText('4 inputs')
    await expect(sendModal).toContainText('₳0.178521')
    await sendModal.getByRole('button', { name: 'Cancel' }).click()
    await expect(sendModal).toBeHidden()

    // Open Create Wallet Entry wizard
    await page.getByRole('button', { name: 'Create Entry' }).click()
    await expect(page.getByRole('heading', { name: 'Create Wallet Entry' })).toBeVisible()

    // Validate missing fields toast before filling form
    await page.getByRole('button', { name: 'Create Wallet Entry' }).click()
    await expect(page.locator('.jm-toast-danger')).toContainText('You must fill out all fields.')

    // Fill Payment wallet with auto-generated keys
    await page.locator('#name-input').fill('ops_reserve')
    await page.locator('input[name="wallet-entry-type"][value="payment"]').check()
    await page.getByLabel('Generate Keys Automatically').check()
    await page.getByRole('button', { name: 'Create Wallet Entry' }).click()

    // Authorize wallet creation with spending password
    const spModal = page.locator('#modal-spending-password-confirm')
    await expect(spModal).toBeVisible()
    await expect(spModal.getByTestId('spending-password-action')).toHaveText(
      'Create Payment Wallet'
    )
    await expect(spModal.getByTestId('spending-password-target')).toHaveText('ops_reserve')

    const createWalletSent = jormanager.waitForSend('/jormanager/createwalletentry')
    await spModal.locator('#spending-password-input').fill(VALID_SPENDING_PASSWORD)
    await spModal.locator('#modal-confirm').click()
    await createWalletSent

    // Wizard closes and newly created wallet entry appears in Wallet Entries table
    await expect(page.getByRole('heading', { name: 'Wallet & Treasury' })).toBeVisible()
    await expect(page.getByRole('region', { name: 'Wallet Entries' })).toContainText('ops_reserve')
  })

  test('downloads encrypted jormanager_backup.tar.age via Blob and surfaces HTTP 401/500 errors inline in SpendingPasswordConfirmModal', async ({
    page,
    jormanager
  }) => {
    void jormanager
    await page.goto('/wallet')
    await expect(page.getByRole('heading', { name: 'Wallet & Treasury' })).toBeVisible()

    const spModal = page.locator('#modal-spending-password-confirm')
    await page.getByRole('button', { name: 'Save Backup' }).click()
    await expect(spModal).toBeVisible()
    await expect(spModal.getByTestId('spending-password-action')).toHaveText('Download Key Backup')
    await expect(spModal.getByTestId('spending-password-target')).toHaveText(
      'Encrypted Key Archive (jormanager_backup.tar.age)'
    )

    // HTTP 401 wrong password stays in modal with inline error
    await spModal.locator('#spending-password-input').fill('wrong-backup-password')
    await spModal.locator('#modal-confirm').click()
    await expect(spModal.getByTestId('spending-password-error')).toContainText(
      'Invalid spending password!'
    )
    await expect(spModal).toBeVisible()

    // HTTP 500 server error stays in modal with inline error
    await spModal.locator('#spending-password-input').fill('__simulate_500__')
    await spModal.locator('#modal-confirm').click()
    await expect(spModal.getByTestId('spending-password-error')).toContainText(
      'Failed to generate key backup archive.'
    )
    await expect(spModal).toBeVisible()

    // Valid password triggers jormanager_backup.tar.age Blob download and closes modal
    const downloadPromise = page.waitForEvent('download')
    await spModal.locator('#spending-password-input').fill(VALID_SPENDING_PASSWORD)
    await spModal.locator('#modal-confirm').click()
    const download = await downloadPromise
    expect(download.suggestedFilename()).toBe('jormanager_backup.tar.age')
    await expect(spModal).toBeHidden()
  })
})
