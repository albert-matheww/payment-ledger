import { useRef, useState, type FormEvent } from 'react'
import type { Desk } from '../Dashboard.tsx'
import { newKey, type Payout } from '../lib/api.ts'
import { formatPaise } from '../lib/money.ts'
import { time } from '../lib/names.ts'
import { usePoll } from '../lib/use-poll.ts'

const STATUS = { PROCESSING: 'Waiting', PROCESSED: 'Paid out', REJECTED: 'Rejected' }

export function Payouts({ desk }: { desk: Desk }) {
  const [payouts, reload] = usePoll(() => desk.api.get<Payout[]>('/v1/payouts'), desk.fail)
  const owed = desk.accounts.filter((a) => a.code.startsWith('merchant:') && a.balance > 0)
  const [chosen, setChosen] = useState('')
  const merchant = owed.some((a) => a.code === chosen) ? chosen : (owed[0]?.code ?? '')
  const key = useRef({ merchant: '', value: '' })

  async function run(action: () => Promise<string>) {
    await desk.act(action)
    await reload()
  }

  function pay(event: FormEvent) {
    event.preventDefault()
    run(async () => {
      if (key.current.merchant !== merchant) key.current = { merchant, value: newKey() }
      await desk.api.post('/v1/payouts', { merchant: merchant.slice('merchant:'.length) }, key.current.value)
      key.current = { merchant: '', value: '' }
      return 'Payout sent to the bank.'
    })
  }

  return (
    <>
      <p>A payout sends a merchant everything it is owed, out of money that has already reached the bank.</p>
      {owed.length === 0 ? (
        <p className="empty">No merchant is owed money right now.</p>
      ) : (
        <form className="line" onSubmit={pay}>
          <label>
            Merchant
            <select value={merchant} onChange={(e) => setChosen(e.target.value)}>
              {owed.map((account) => (
                <option key={account.code} value={account.code}>
                  {account.code.slice('merchant:'.length)}, owed ₹{formatPaise(account.balance)}
                </option>
              ))}
            </select>
          </label>
          <button disabled={desk.busy}>Pay out</button>
        </form>
      )}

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
            <th scope="col">Status</th>
            <th scope="col">Next step</th>
          </tr>
        </thead>
        <tbody>
          {payouts?.map((payout) => (
            <tr key={payout.id}>
              <td className="wide">{time(payout.createdAt)}</td>
              <td>{payout.merchant}</td>
              <td className="num">{formatPaise(payout.amount)}</td>
              <td>
                <span className={`status ${payout.status.toLowerCase()}`}>{STATUS[payout.status]}</span>
              </td>
              <td className="actions">
                {payout.status === 'PROCESSING' &&
                  (
                    [
                      ['PROCESSED', 'Bank accepts', 'The bank paid the merchant.'],
                      ['REJECTED', 'Bank rejects', 'The bank refused. The merchant is owed the money again.'],
                    ] as const
                  ).map(([result, label, done]) => (
                    <button
                      key={result}
                      className="quiet"
                      disabled={desk.busy}
                      onClick={() =>
                        run(async () => {
                          await desk.api.post(`/v1/payouts/${payout.id}/simulate`, { result })
                          return done
                        })
                      }
                    >
                      {label}
                    </button>
                  ))}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </>
  )
}
