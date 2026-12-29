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
    await expect(page).toHaveURL(/host=2/)
    const diagnostics = page.getByTestId('host-diagnostics-panel')
    await expect(diagnostics).toContainText('relay-eu-1.stakepool.io')
    await expect(diagnostics.getByTestId('diagnostics-capabilities-section')).toContainText(
      '5 / 5 passed'
    )
    await expect(diagnostics.getByTestId('diagnostics-sudo-value')).toHaveText('Ready')

    // Open Add host modal and provision a new remote relay host
    await page.getByTestId('add-host-btn').click()
    const modal = page.locator('#modal-edit-host')
    await expect(modal).toBeVisible()
    await expect(modal).toContainText('Add host')

    await modal.locator('#hostname-input').fill('relay-us-west.stakepool.io')
    await modal.locator('#ssh-user-input').fill('cardano')
    await modal.locator('#ssh-port-input').fill('2200')
    await modal.locator('#ssh-key-input').fill('/home/cardano/.ssh/id_ed25519')
    await modal.locator('#cardano-cli-input').fill('/usr/local/bin/cardano-cli')
    await modal.locator('#cardano-node-input').fill('/usr/local/bin/cardano-node')
    await modal.locator('#node-home-path-input').fill('/opt/cardano/cnode')

    const addHostSent = jormanager.waitForSend('/jormanager/addhost')
    await modal.getByRole('button', { name: 'Save host' }).click()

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

  test('validates inline spending-password authorization (zero nested modals) for Block Schedule on Blocks view', async ({
    page,
    jormanager
  }) => {
    await page.goto('/blocks')
    await expect(page.getByRole('heading', { name: 'Blocks', exact: true })).toBeVisible()

    // Filter blocks table using borderless inline status tabs and verify URL sync
    const filterGroup = page.getByRole('group', { name: 'Filter blocks by status' })
    await filterGroup.getByRole('button', { name: /Forged/ }).click()
    await expect(page).toHaveURL(/status=forged/)
    const scheduleRegion = page.getByRole('region', { name: 'Block Production Schedule' })
    await expect(scheduleRegion).toContainText('fedcba98…')
    await expect(scheduleRegion).not.toContainText('89abcdef…')

    // Reset filter back to All
    await filterGroup.getByRole('button', { name: /All/ }).click()
    await expect(scheduleRegion).toContainText('89abcdef…')

    // Open Calculate block schedule modal, choose Future epoch, and advance to inline SpendingPasswordStep
    await page.getByRole('button', { name: 'Calculate block schedule' }).click()
    const scheduleModal = page.locator('#modal-leader-logs')
    await expect(scheduleModal).toBeVisible()
    await scheduleModal.getByText('Future epoch').click()
    await scheduleModal.getByRole('button', { name: 'Calculate block schedule' }).click()

    // Verify inline authorization step renders inside the active modal (no stacked SpendingPasswordConfirmModal)
    await expect(page.locator('#modal-spending-password-confirm')).toBeHidden()
    const inlineAuth = scheduleModal.getByTestId('spending-password-step')
    await expect(inlineAuth).toBeVisible()
    await expect(inlineAuth.getByTestId('spending-password-action')).toHaveText(
      'Calculate block schedule'
    )
    await expect(inlineAuth.getByTestId('spending-password-detail')).toContainText(
      'Future epoch (525) VRF slot schedule'
    )

    // 1. Empty password validation error
    await inlineAuth.locator('#modal-confirm').click()
    await expect(inlineAuth.getByTestId('spending-password-error')).toContainText(
      'Enter your spending password to continue.'
    )

    // 2. Wrong password server error keeps modal open with inline danger alert
    await inlineAuth.locator('#spending-password-input').fill('wrong-passphrase')
    await inlineAuth.locator('#modal-confirm').click()
    await expect(inlineAuth.getByTestId('spending-password-error')).toContainText(
      'Invalid spending password!'
    )

    // 3. Valid spending password authorizes STOMP request and closes the modal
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
    await inlineAuth.locator('#spending-password-input').fill(VALID_SPENDING_PASSWORD)
    await inlineAuth.locator('#modal-confirm').click()

    const authorizedFrame = await leaderLogsSent
    expect(authorizedFrame.parsedBody).toEqual({
      requestType: 'futureEpoch',
      spendingPassword: VALID_SPENDING_PASSWORD
    })

    await expect(scheduleModal).toBeHidden()
    await expect(page.locator('.jm-toast-success')).toContainText('Block Schedule')
  })

  test('creates a generated-key wallet via wizard and plans UTxO defragmentation fees', async ({
    page,
    jormanager
  }) => {
    await page.goto('/wallet')
    await expect(page.getByRole('heading', { name: 'Wallet', exact: true })).toBeVisible()

    // Open Defragment UTxOs modal on multi-UTxO payment wallet and verify STOMP fee plan
    await page.getByTestId('defragment-utxos-btn').click()
    const sendModal = page.locator('#modal-send-ada')
    await expect(sendModal).toBeVisible()
    await expect(sendModal.getByTestId('tx-plan-summary')).toContainText('4 inputs')
    await expect(sendModal).toContainText('₳0.178521')
    await sendModal.getByRole('button', { name: 'Cancel' }).click()
    await expect(sendModal).toBeHidden()

    // Open Add wallet wizard
    await page.getByRole('button', { name: 'Add wallet' }).click()
    await expect(page.getByRole('heading', { name: 'Add wallet', exact: true })).toBeVisible()

    // Validate missing fields toast before filling form
    await page.getByRole('button', { name: 'Add wallet' }).click()
    await expect(page.locator('.jm-toast-danger')).toContainText('You must fill out all fields.')

    // Fill Payment wallet with auto-generated keys
    await page.locator('#name-input').fill('ops_reserve')
    await page.locator('input[name="wallet-entry-type"][value="payment"]').check()
    await page.getByLabel('Generate Keys Automatically').check()
    await page.getByRole('button', { name: 'Add wallet' }).click()

    // Authorize wallet creation with top-level spending password modal
    const spModal = page.locator('#modal-spending-password-confirm')
    await expect(spModal).toBeVisible()
    await expect(spModal.getByTestId('spending-password-action')).toHaveText(
      'Add payment wallet'
    )
    await expect(spModal.getByTestId('spending-password-target')).toHaveText('ops_reserve')

    const createWalletSent = jormanager.waitForSend('/jormanager/createwalletentry')
    await spModal.locator('#spending-password-input').fill(VALID_SPENDING_PASSWORD)
    await spModal.locator('#modal-confirm').click()
    await createWalletSent

    // Wizard closes and newly created wallet appears in Wallet table
    await expect(page.getByRole('heading', { name: 'Wallet', exact: true })).toBeVisible()
    await expect(page.getByRole('region', { name: 'Wallets' })).toContainText('ops_reserve')
  })

  test('downloads encrypted jormanager_backup.tar.age via Blob and surfaces HTTP 401/500 errors inline in SpendingPasswordConfirmModal', async ({
    page,
    jormanager
  }) => {
    void jormanager
    await page.goto('/wallet')
    await expect(page.getByRole('heading', { name: 'Wallet', exact: true })).toBeVisible()

    const spModal = page.locator('#modal-spending-password-confirm')
    await page.getByRole('button', { name: 'Download backup' }).click()
    await expect(spModal).toBeVisible()
    await expect(spModal.getByTestId('spending-password-action')).toHaveText('Download backup')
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
