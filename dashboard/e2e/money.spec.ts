import { expect, test, type Page } from '@playwright/test'

const adminKey = process.env.APP_ADMIN_KEY ?? 'ci-admin-key'

/** Follows ₹1,500 of payments through failures, a refund, settlement and payout. */
test('money stays accounted for from payment to payout', async ({ page }) => {
  await page.goto('/')
  await page.getByLabel('Admin key').fill(adminKey)
  await page.getByRole('button', { name: 'Create company' }).click()

  await pay(page, 'Customer pays')
  await expect(balance(page, 'Held by the gateway')).toContainText('500.00')

  await page.getByRole('button', { name: 'Send that request again' }).click()
  await expect(page.getByRole('status')).toContainText('Nothing was created twice')
  await expect(page.locator('main tbody tr')).toHaveCount(1)

  await pay(page, 'Pays, webhook arrives three times')
  await expect(balance(page, 'Held by the gateway')).toContainText('1,000.00')

  await pay(page, 'Pays, but the webhook is lost')
  // The sweeper has to notice this one by itself.
  await expect(page.locator('main .status.succeeded')).toHaveCount(3, { timeout: 40_000 })
  await expect(balance(page, 'Held by the gateway')).toContainText('1,500.00')

  await page.getByRole('button', { name: 'Refund', exact: true }).first().click()
  await page.getByLabel('Refund amount in rupees').fill('200')
  await page.getByRole('button', { name: 'Send refund' }).click()
  await tab(page, 'Refunds')
  await page.getByRole('button', { name: 'Complete', exact: true }).click()
  await expect(page.locator('main .status.processed')).toHaveText('Refunded')

  // The payment now says so, and offers only what is left.
  await tab(page, 'Payments')
  await expect(page.getByText('Refunds 200.00')).toBeVisible()
  await page.getByRole('button', { name: 'Refund', exact: true }).first().click()
  await expect(page.getByLabel('Refund amount in rupees')).toHaveValue('300.00')
  await page.getByRole('button', { name: 'Cancel' }).click()

  await tab(page, 'Payouts')
  await page.getByRole('button', { name: 'Pay out' }).click()
  await expect(page.getByRole('status')).toContainText('Not enough settled money')

  await tab(page, 'Settlement')
  await page.getByRole('button', { name: "Get the gateway's report" }).click()
  const firstAmount = page.locator('main input.num').first()
  await firstAmount.fill('499')
  await page.getByRole('button', { name: 'Check and book it' }).click()
  await expect(page.getByRole('heading', { name: 'Not booked. Fix these first.' })).toBeVisible()
  await expect(page.getByText('The amounts differ')).toBeVisible()

  await firstAmount.fill('500')
  await page.getByRole('button', { name: 'Check and book it' }).click()
  await expect(page.getByRole('heading', { name: 'Booked: ₹1,300.00 reached the bank.' })).toBeVisible()

  await tab(page, 'Payouts')
  await page.getByRole('button', { name: 'Pay out' }).click()
  await page.getByRole('button', { name: 'Bank accepts' }).click()
  await expect(page.locator('main .status.processed')).toHaveText('Paid out')

  // Only our fee is left in the bank: 3 × ₹10, less ₹4 returned with the refund.
  await expect(balance(page, 'In the bank')).toContainText('26.00')
  await expect(balance(page, 'Our fees')).toContainText('26.00')
  await expect(page.getByTestId('balance-check')).toHaveText('The books balance.')
  await page.screenshot({ path: 'test-results/payouts.png' })

  // On a phone, nothing may hide off the right edge. A waiting payment has the
  // widest control of any row.
  await tab(page, 'Payments')
  await page.getByRole('button', { name: 'Create payment' }).click()
  await expect(page.locator('main tbody select')).toBeVisible()
  await page.setViewportSize({ width: 390, height: 844 })
  const sideways = await page.locator('main').evaluate((main) => main.scrollWidth - main.clientWidth)
  expect(sideways, 'pixels hidden off the right edge').toBe(0)
  await page.setViewportSize({ width: 1280, height: 720 })

  await tab(page, 'Journal')
  await expect(page.getByText('Payout processed')).toBeVisible()
  await page.screenshot({ path: 'test-results/journal.png' })
})

async function tab(page: Page, name: string) {
  await page.getByRole('navigation').getByRole('button', { name }).click()
}

function balance(page: Page, account: string) {
  return page.locator('aside tr', { hasText: account })
}

async function pay(page: Page, scenario: string) {
  const before = await page.locator('main tbody tr').count()
  await page.getByRole('button', { name: 'Create payment' }).click()
  await expect(page.locator('main tbody tr')).toHaveCount(before + 1)
  await page.locator('main tbody select').selectOption({ label: scenario })
  await expect(page.getByRole('status')).toContainText(/Paid/)
}
