import { useState } from 'react'
import type { Desk } from '../Dashboard.tsx'
import { newKey, type GatewayReport, type Reconciliation } from '../lib/api.ts'
import { formatPaise, parseRupees } from '../lib/money.ts'
import { usePoll } from '../lib/use-poll.ts'

// Amounts are text while being edited, so they can be typed wrong on purpose.
type Row = { kind: 'payment' | 'refund'; ref: string; paymentRef: string; amount: string }

const PROBLEMS: Record<string, string> = {
  UNKNOWN_ORDER: 'We have no such order',
  UNKNOWN_REFUND: 'We have no such refund',
  NOT_RECORDED: 'The gateway moved money we have not recorded',
  AMOUNT_MISMATCH: 'The amounts differ',
  PAYMENT_REF_MISMATCH: 'The payment reference differs',
  ALREADY_SETTLED: 'Settled by an earlier report',
  DUPLICATE_LINE: 'Listed twice',
}

export function Settlement({ desk }: { desk: Desk }) {
  const [history, reload] = usePoll(() => desk.api.get<Reconciliation[]>('/v1/reconciliation'), desk.fail)
  const [report, setReport] = useState<{ id: string; rows: Row[] } | null>(null)
  const [result, setResult] = useState<Reconciliation | null>(null)

  function fetchReport() {
    desk.act(async () => {
      const gateway = await desk.api.get<GatewayReport>('/v1/mock-report')
      setResult(null)
      setReport({
        id: `report-${newKey().slice(0, 8)}`,
        rows: [
          ...gateway.lines.map((line) => ({
            kind: 'payment' as const,
            ref: line.orderRef,
            paymentRef: line.paymentRef,
            amount: formatPaise(line.amount),
          })),
          ...gateway.refunds.map((line) => ({
            kind: 'refund' as const,
            ref: line.refundRef,
            paymentRef: '',
            amount: formatPaise(line.amount),
          })),
        ],
      })
    })
  }

  async function close() {
    await desk.act(async () => {
      const lines: GatewayReport['lines'] = []
      const refunds: GatewayReport['refunds'] = []
      for (const row of report!.rows) {
        const amount = parseRupees(row.amount)
        if (amount === null) throw new Error(`"${row.amount}" is not an amount.`)
        if (row.kind === 'payment') lines.push({ orderRef: row.ref, paymentRef: row.paymentRef, amount })
        else refunds.push({ refundRef: row.ref, amount })
      }
      const reply = await desk.api.post<Reconciliation>('/v1/reconciliation', {
        reportId: report!.id,
        lines,
        refunds,
      })
      setResult(reply.data)
      if (reply.data.status === 'CLOSED') setReport(null)
    })
    await reload()
  }

  function edit(index: number, amount: string | null) {
    const rows =
      amount === null
        ? report!.rows.filter((_, i) => i !== index)
        : report!.rows.map((row, i) => (i === index ? { ...row, amount } : row))
    setReport({ ...report!, rows })
  }

  return (
    <>
      <p>
        The gateway reports what it is sending to our bank. It is booked only when every line matches our records. Change
        an amount to see a mismatch block it.
      </p>
      <div className="line">
        <button className={report ? 'quiet' : ''} disabled={desk.busy} onClick={fetchReport}>
          Get the gateway's report
        </button>
        {report && (
          <button disabled={desk.busy || report.rows.length === 0} onClick={close}>
            Check and book it
          </button>
        )}
      </div>

      {report && report.rows.length === 0 && <p className="empty">The gateway has nothing to settle yet.</p>}
      {report && report.rows.length > 0 && (
        <table className="ledger">
          <thead>
            <tr>
              <th scope="col">Line</th>
              <th scope="col">Reference</th>
              <th scope="col" className="num">
                Amount ₹
              </th>
              <th scope="col">Change</th>
            </tr>
          </thead>
          <tbody>
            {report.rows.map((row, index) => (
              <tr key={row.ref}>
                <td>{row.kind === 'payment' ? 'Payment' : 'Less refund'}</td>
                <td className="ref">{row.ref}</td>
                <td className="num">
                  <input
                    aria-label={`Amount for ${row.ref}`}
                    className="num"
                    value={row.amount}
                    onChange={(e) => edit(index, e.target.value)}
                  />
                </td>
                <td>
                  <button className="quiet" onClick={() => edit(index, null)}>
                    Leave out
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      {result && (
        <section className="result" aria-live="polite">
          <h2 className={result.status === 'CLOSED' ? 'balanced' : 'unbalanced'}>
            {result.status === 'CLOSED'
              ? `Booked: ₹${formatPaise(result.total)} reached the bank.`
              : 'Not booked. Fix these first.'}
          </h2>
          {result.exceptions.length > 0 && (
            <table className="ledger">
              <thead>
                <tr>
                  <th scope="col">Reference</th>
                  <th scope="col">Problem</th>
                  <th scope="col" className="num">
                    Reported ₹
                  </th>
                  <th scope="col" className="num">
                    Recorded ₹
                  </th>
                </tr>
              </thead>
              <tbody>
                {result.exceptions.map((problem, index) => (
                  <tr key={index}>
                    <td className="ref">{problem.ref}</td>
                    <td>{PROBLEMS[problem.problem] ?? problem.problem}</td>
                    <td className="num">{formatPaise(problem.reported)}</td>
                    <td className="num">{problem.recorded === null ? '' : formatPaise(problem.recorded)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {result.awaitingSettlement.length > 0 && (
            <p>Paid but not in this report: {result.awaitingSettlement.join(', ')}</p>
          )}
        </section>
      )}

      {history && history.length > 0 && (
        <>
          <h2>Earlier reports</h2>
          <table className="ledger">
            <thead>
              <tr>
                <th scope="col">Report</th>
                <th scope="col">Status</th>
                <th scope="col" className="num">
                  Lines matched
                </th>
                <th scope="col" className="num">
                  Net ₹
                </th>
              </tr>
            </thead>
            <tbody>
              {history.map((item) => (
                <tr key={item.reportId}>
                  <td>{item.reportId}</td>
                  <td>
                    <span className={`status ${item.status.toLowerCase()}`}>
                      {item.status === 'CLOSED' ? 'Booked' : 'Blocked'}
                    </span>
                  </td>
                  <td className="num">{item.matched}</td>
                  <td className="num">{formatPaise(item.total)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
    </>
  )
}
