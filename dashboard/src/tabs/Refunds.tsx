import type { Desk } from '../Dashboard.tsx'
import { mockGateway, type Refund } from '../lib/api.ts'
import { formatPaise } from '../lib/money.ts'
import { short, time } from '../lib/names.ts'
import { usePoll } from '../lib/use-poll.ts'

const SCENARIOS = [
  ['SUCCESS', 'Complete', 'The gateway sent the money back.'],
  ['FAIL', 'Fail', 'The gateway could not refund it. The merchant and the fee get their shares back.'],
  [
    'LOST_WEBHOOK',
    'Complete, lose the webhook',
    'Refunded, but nobody told us. The sweeper will find it after about a minute.',
  ],
] as const

const STATUS = { PENDING: 'Waiting', PROCESSED: 'Refunded', FAILED: 'Failed' }

export function Refunds({ desk }: { desk: Desk }) {
  const [refunds, reload] = usePoll(() => desk.api.get<Refund[]>('/v1/refunds'), desk.fail)

  return (
    <>
      <p>A refund takes the money from the merchant first, then asks the gateway. Play the gateway here.</p>
      <table className="ledger stack">
        <thead>
          <tr>
            <th scope="col" className="wide">
              Time
            </th>
            <th scope="col">Payment</th>
            <th scope="col" className="num">
              Amount ₹
            </th>
            <th scope="col" className="num wide">
              Fee returned ₹
            </th>
            <th scope="col">Status</th>
            <th scope="col">Next step</th>
          </tr>
        </thead>
        <tbody>
          {refunds?.map((refund) => (
            <tr key={refund.id}>
              <td className="wide">{time(refund.createdAt)}</td>
              <td>{short(refund.paymentId)}</td>
              <td className="num">{formatPaise(refund.amount)}</td>
              <td className="num wide">{formatPaise(refund.feeShare)}</td>
              <td>
                <span className={`status ${refund.status.toLowerCase()}`}>{STATUS[refund.status]}</span>
              </td>
              <td className="actions">
                {refund.status === 'PENDING' &&
                  refund.gatewayRef?.startsWith('rfnd_mock_') &&
                  SCENARIOS.map(([scenario, label, done]) => (
                    <button
                      key={scenario}
                      className="quiet"
                      disabled={desk.busy}
                      onClick={async () => {
                        await desk.act(async () => {
                          await mockGateway(`refunds/${refund.gatewayRef}/settle`, scenario)
                          return done
                        })
                        await reload()
                      }}
                    >
                      {label}
                    </button>
                  ))}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {refunds?.length === 0 && <p className="empty">No refunds yet. Refund a successful payment under Payments.</p>}
    </>
  )
}
