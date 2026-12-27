import type { Client, Payment, PaymentView } from './api.ts'

declare global {
  interface Window {
    Razorpay?: new (options: Record<string, unknown>) => { open: () => void }
  }
}

function loadCheckout(): Promise<void> {
  if (window.Razorpay) return Promise.resolve()
  return new Promise((resolve, reject) => {
    const script = document.createElement('script')
    script.src = 'https://checkout.razorpay.com/v1/checkout.js'
    script.onload = () => resolve()
    script.onerror = () => {
      script.remove()
      reject(new Error('Could not load Razorpay Checkout.'))
    }
    document.head.append(script)
  })
}

/** Razorpay's own test checkout. The webhook, not this page, confirms the money. */
export async function openCheckout(api: Client, payment: Payment): Promise<void> {
  const view = await api.get<PaymentView>(`/v1/payments/${payment.id}`)
  await loadCheckout()
  new window.Razorpay!({
    key: view.checkoutKey,
    order_id: view.payment.orderRef,
    name: 'Payment ledger (test)',
    handler: (result: { razorpay_payment_id: string; razorpay_signature: string }) => {
      api
        .post(`/v1/payments/${payment.id}/checkout-result`, {
          paymentRef: result.razorpay_payment_id,
          signature: result.razorpay_signature,
        })
        .catch(() => {}) // Only a hint to check sooner; the sweeper checks anyway.
    },
  }).open()
}
