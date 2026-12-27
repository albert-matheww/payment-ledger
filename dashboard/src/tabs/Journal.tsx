import type { Desk } from '../Dashboard.tsx'
import type { Entry } from '../lib/api.ts'
import { formatPaise } from '../lib/money.ts'
import { accountName, time } from '../lib/names.ts'
import { usePoll } from '../lib/use-poll.ts'

/** "refund.requested" becomes "Refund requested". */
function title(kind: string): string {
  const words = kind.replace('.', ' ')
  return words.charAt(0).toUpperCase() + words.slice(1)
}

export function Journal({ desk }: { desk: Desk }) {
  const [entries] = usePoll(() => desk.api.get<Entry[]>('/v1/entries'), desk.fail)

  return (
    <>
      <p>Every movement of money, newest first. Entries are never changed or deleted, only followed by new ones.</p>
      <table className="ledger journal">
        <thead>
          <tr>
            <th scope="col">Entry</th>
            <th scope="col" className="num">
              Debit ₹
            </th>
            <th scope="col" className="num">
              Credit ₹
            </th>
          </tr>
        </thead>
        {entries?.map((entry) => (
          <tbody key={entry.id}>
            <tr className="head">
              <th scope="rowgroup" colSpan={3}>
                {title(entry.kind)}
                <small>
                  {time(entry.at)}, {entry.description}
                </small>
              </th>
            </tr>
            {/* Debits first; credit lines are indented, as in a paper journal. */}
            {[...entry.lines]
              .sort((a, b) => b.amount - a.amount)
              .map((line, index) => (
                <tr key={index}>
                  <td className={line.amount < 0 ? 'credit' : ''}>{accountName(line.account)}</td>
                  <td className="num">{line.amount > 0 ? formatPaise(line.amount) : ''}</td>
                  <td className="num">{line.amount < 0 ? formatPaise(-line.amount) : ''}</td>
                </tr>
              ))}
          </tbody>
        ))}
      </table>
      {entries?.length === 0 && <p className="empty">Nothing has been posted yet.</p>}
    </>
  )
}
