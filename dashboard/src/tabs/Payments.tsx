import { useRef, useState, type FormEvent } from 'react'
import type { Desk } from '../Dashboard.tsx'
import { mockGateway, newKey, type Payment, type PaymentView } from '../lib/api.ts'
import { formatPaise, parseRupees } from '../lib/money.ts'
import { time } from '../lib/names.ts'
import { openCheckout } from '../lib/razorpay.ts'
import { usePoll } from '../lib/use-poll.ts'

const SCENARIOS = [
  ['SUCCESS', 'Customer pays', 'Paid. The webhook will post it to the books.'],
  ['DECLINE', 'Card is declined', 'Declined. Nothing is posted, and the customer can try again.'],
  [
    'LOST_WEBHOOK',
    'Pays, but the webhook is lost',
    'Paid, but nobody told us. The books wait until the sweeper asks the gateway, after about a minute.',
  ],
  ['DUPLICATE_WEBHOOK', 'Pays, webhook arrives three times', 'Paid, and announced three times. It is posted once.'],
  [
    'OUT_OF_ORDER',
    'Pays, then a late failure arrives',
    'Paid, then a stale failure arrived. The success stands.',
  ],
] as const

type Draft = { merchant: string; amount: number; key: string }

const STATUS = { PENDING: 'Waiting', SUCCEEDED: 'Succeeded', FAILED: 'Failed', EXPIRED: 'Expired' }

export function Payments({ desk }: { desk: Desk }) {
  const { api, act, fail, busy } = desk
  const [payments, reload] = usePoll(() => api.get<Payment[]>('/v1/payments'), fail)
  const [merchant, setMerchant] = useState('chai-corner')
  const [amount, setAmount] = useState('500')
  const [sent, setSent] = useState<Draft | null>(null)
  const [refunding, setRefunding] = useState<string | null>(null)
  // Kept until a request succeeds, so retrying a failed one cannot pay twice.
  const draft = useRef<Draft | null>(null)

  async function run(action: () => Promise<string | void>) {
    await act(action)
    await reload()
  }

  async function submit(request: Draft) {
    const reply = await api.post<PaymentView>(
      '/v1/payments',
      { merchant: request.merchant, amount: request.amount },
      request.key,
    )
    setSent(request)
    return reply.replayed
      ? 'Same key, same request: you got the first payment back. Nothing was created twice.'
      : 'Payment created. Now choose what the customer does.'
  }

  function create(event: FormEvent) {
    event.preventDefault()
    run(async () => {
      const paise = parseRupees(amount)
      if (paise === null) throw new Error('Enter an amount in rupees, such as 499 or 499.50.')
      const same = draft.current?.merchant === merchant && draft.current.amount === paise
      const request = same ? draft.current! : { merchant, amount: paise, key: newKey() }
      draft.current = request
      const done = await submit(request)
      draft.current = null
      return done
    })
  }

  return (
    <>
      <form className="line" onSubmit={create}>
        <label>
          Merchant
          <input
            value={merchant}
            onChange={(e) => setMerchant(e.target.value)}
            pattern="[a-z0-9_\-]{1,40}"
            title="Small letters, digits, - and _"
            required
          />
        </label>
        <label>
          Amount ₹
          <input value={amount} onChange={(e) => setAmount(e.target.value)} inputMode="decimal" required />
        </label>
        <button disabled={busy}>Create payment</button>
        {sent && (
          <button type="button" className="quiet" disabled={busy} onClick={() => run(() => submit(sent))}>
            Send that request again
          </button>
        )}
      </form>

      <table className="ledger stack">
        <thead>
          <tr>
            <th scope="col" className="wide">
              Time
            </th>
            <th scope="col">Merchant</th>
            <th scope="col" className="num">
              Amount ₹
            </th>
            <th scope="col" className="num wide">
              Fee ₹
            </th>
            <th scope="col">Status</th>
            <th scope="col">Next step</th>
          </tr>
        </thead>
        <tbody>
          {payments?.map((payment) => (
            <tr key={payment.id}>
              <td className="wide">{time(payment.createdAt)}</td>
              <td>{payment.merchant}</td>
              <td className="num">
                {formatPaise(payment.amount)}
                {payment.refunded > 0 && <small>Refunds {formatPaise(payment.refunded)}</small>}
              </td>
              <td className="num wide">{formatPaise(payment.fee)}</td>
              <td>
                <span className={`status ${payment.status.toLowerCase()}`}>{STATUS[payment.status]}</span>
                {payment.status === 'PENDING' && payment.failureReason && (
                  <small>Last attempt: {payment.failureReason.replaceAll('_', ' ')}</small>
                )}
              </td>
              <td>
                {payment.status === 'PENDING' && payment.gateway === 'mock' && payment.orderRef && (
                  <select
                    aria-label={`What the customer does for ${formatPaise(payment.amount)}`}
                    value=""
                    disabled={busy}
                    onChange={(e) => {
                      const [scenario, , done] = SCENARIOS.find((s) => s[0] === e.target.value)!
                      run(async () => {
                        await mockGateway(`orders/${payment.orderRef}/pay`, scenario)
                        return done
                      })
                    }}
                  >
                    <option value="" disabled>
                      Choose what happens
                    </option>
                    {SCENARIOS.map(([value, label]) => (
                      <option key={value} value={value}>
                        {label}
                      </option>
                    ))}
                  </select>
                )}
                {payment.status === 'PENDING' && payment.gateway === 'razorpay' && (
                  <button className="quiet" disabled={busy} onClick={() => run(() => openCheckout(api, payment))}>
                    Open test checkout
                  </button>
                )}
                {payment.status === 'SUCCEEDED' && payment.refunded >= payment.amount && (
                  <small>Nothing left to refund</small>
                )}
                {payment.status === 'SUCCEEDED' &&
                  payment.refunded < payment.amount &&
                  (refunding === payment.id ? (
                    <RefundForm desk={desk} payment={payment} done={() => setRefunding(null)} />
                  ) : (
                    <button className="quiet" onClick={() => setRefunding(payment.id)}>
                      Refund
                    </button>
                  ))}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {payments?.length === 0 && <p className="empty">No payments yet. Create one above.</p>}
    </>
  )
}

function RefundForm({ desk, payment, done }: { desk: Desk; payment: Payment; done: () => void }) {
  const [amount, setAmount] = useState(formatPaise(payment.amount - payment.refunded))
  const key = useRef({ amount: -1, value: '' })

  function refund(event: FormEvent) {
    event.preventDefault()
    desk.act(async () => {
      const paise = parseRupees(amount)
      if (paise === null) throw new Error('Enter an amount in rupees, such as 100.')
      if (key.current.amount !== paise) key.current = { amount: paise, value: newKey() }
      await desk.api.post(`/v1/payments/${payment.id}/refunds`, { amount: paise }, key.current.value)
      done()
      return 'Refund sent to the gateway. Finish it under Refunds.'
    })
  }

  return (
    <form className="line inline" onSubmit={refund}>
      <input aria-label="Refund amount in rupees" value={amount} onChange={(e) => setAmount(e.target.value)} />
      <button disabled={desk.busy}>Send refund</button>
      <button type="button" className="quiet" onClick={done}>
        Cancel
      </button>
    </form>
  )
}
