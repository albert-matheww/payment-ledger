import { useEffect, useRef, useState } from 'react'
import { accountName } from './lib/names.ts'
import { formatPaise } from './lib/money.ts'
import type { Account } from './lib/api.ts'

/** Assets and expenses normally sit on the debit side, the rest on the credit side. */
function sides(account: Account): [debit: number, credit: number] {
  const debitNormal = account.type === 'ASSET' || account.type === 'EXPENSE'
  const debit = debitNormal ? account.balance : -account.balance
  return debit >= 0 ? [debit, 0] : [0, -debit]
}

export function TrialBalance({ accounts }: { accounts: Account[] | null }) {
  const previous = useRef<Map<string, number> | null>(null)
  const [changed, setChanged] = useState<string[]>([])

  useEffect(() => {
    if (!accounts) return
    const before = previous.current
    previous.current = new Map(accounts.map((a) => [a.code, a.balance]))
    if (!before) return
    const moved = accounts.filter((a) => (before.get(a.code) ?? 0) !== a.balance).map((a) => a.code)
    if (moved.length > 0) setChanged(moved)
  }, [accounts])

  useEffect(() => {
    if (changed.length === 0) return
    const timer = window.setTimeout(() => setChanged([]), 1800)
    return () => window.clearTimeout(timer)
  }, [changed])

  const rows = (accounts ?? []).map((account) => ({ account, sides: sides(account) }))
  const debit = rows.reduce((sum, row) => sum + row.sides[0], 0)
  const credit = rows.reduce((sum, row) => sum + row.sides[1], 0)

  return (
    <section aria-labelledby="trial-balance">
      <h2 id="trial-balance">Trial balance</h2>
      <table className="ledger trial">
        <thead>
          <tr>
            <th scope="col">Account</th>
            <th scope="col" className="num">
              Debit ₹
            </th>
            <th scope="col" className="num">
              Credit ₹
            </th>
          </tr>
        </thead>
        <tbody>
          {rows.map(({ account, sides: [dr, cr] }) => (
            <tr key={account.code} className={changed.includes(account.code) ? 'changed' : ''}>
              <th scope="row">
                {accountName(account.code)}
                <small>{account.code}</small>
              </th>
              <td className="num">{dr ? formatPaise(dr) : cr ? '' : formatPaise(0)}</td>
              <td className="num">{cr ? formatPaise(cr) : ''}</td>
            </tr>
          ))}
        </tbody>
        <tfoot>
          <tr>
            <th scope="row">Total</th>
            <td className="num total" data-testid="total-debit">
              {formatPaise(debit)}
            </td>
            <td className="num total" data-testid="total-credit">
              {formatPaise(credit)}
            </td>
          </tr>
        </tfoot>
      </table>
      {accounts && (
        <p className={debit === credit ? 'balanced' : 'unbalanced'} data-testid="balance-check">
          {debit === credit ? 'The books balance.' : 'The books do not balance.'}
        </p>
      )}
    </section>
  )
}
