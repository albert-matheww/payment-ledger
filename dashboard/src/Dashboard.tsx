import { useCallback, useMemo, useState } from 'react'
import { ApiError, client, type Account, type Client } from './lib/api.ts'
import { usePoll } from './lib/use-poll.ts'
import { Journal } from './tabs/Journal.tsx'
import { Payments } from './tabs/Payments.tsx'
import { Payouts } from './tabs/Payouts.tsx'
import { Refunds } from './tabs/Refunds.tsx'
import { Settlement } from './tabs/Settlement.tsx'
import { TrialBalance } from './TrialBalance.tsx'

/** What every tab needs to talk to the server and report back. */
export type Desk = {
  api: Client
  accounts: Account[]
  say: (tone: 'ok' | 'bad', text: string) => void
  fail: (error: unknown) => void
  /** Runs an action, shows what went wrong if it did, and reloads the books. */
  act: (action: () => Promise<string | void>) => Promise<void>
  busy: boolean
}

const TABS = ['Payments', 'Refunds', 'Payouts', 'Settlement', 'Journal'] as const
const VIEWS = { Payments, Refunds, Payouts, Settlement, Journal }

export function Dashboard({ apiKey, onSignOut }: { apiKey: string; onSignOut: (why?: string) => void }) {
  const api = useMemo(() => client(apiKey), [apiKey])
  const [tab, setTab] = useState<(typeof TABS)[number]>('Payments')
  const [notice, setNotice] = useState<{ tone: 'ok' | 'bad'; text: string } | null>(null)
  const [busy, setBusy] = useState(false)

  const say = useCallback((tone: 'ok' | 'bad', text: string) => setNotice({ tone, text }), [])
  const fail = useCallback(
    (error: unknown) => {
      if (error instanceof ApiError && error.status === 401) onSignOut('That API key is not known to this server.')
      else say('bad', (error as Error).message)
    },
    [onSignOut, say],
  )

  const [accounts, reload] = usePoll(() => api.get<Account[]>('/v1/accounts'), fail)

  async function act(action: () => Promise<string | void>) {
    setBusy(true)
    setNotice(null)
    try {
      const done = await action()
      if (done) say('ok', done)
    } catch (error) {
      fail(error)
    }
    await reload()
    setBusy(false)
  }

  const desk: Desk = { api, accounts: accounts ?? [], say, fail, act, busy }
  const View = VIEWS[tab]

  return (
    <div className="desk">
      <header>
        <h1>Payment ledger</h1>
        <details className="key">
          <summary>API key</summary>
          <code>{apiKey}</code>
        </details>
        <button className="quiet" onClick={() => onSignOut()}>
          Sign out
        </button>
      </header>

      <aside>
        <TrialBalance accounts={accounts} />
      </aside>

      <main>
        <nav aria-label="Sections">
          {TABS.map((name) => (
            <button
              key={name}
              aria-current={tab === name ? 'page' : undefined}
              onClick={() => {
                setTab(name)
                setNotice(null)
              }}
            >
              {name}
            </button>
          ))}
        </nav>
        <p className={`notice ${notice?.tone ?? ''}`} role="status">
          {notice?.text}
        </p>
        <View desk={desk} />
      </main>
    </div>
  )
}
