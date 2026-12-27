import { useState, type FormEvent } from 'react'
import { createCompany } from './lib/api.ts'

export function Connect({ reason, onConnect }: { reason: string; onConnect: (apiKey: string) => void }) {
  const [name, setName] = useState('Demo company')
  const [adminKey, setAdminKey] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [problem, setProblem] = useState(reason)
  const [busy, setBusy] = useState(false)

  async function create(event: FormEvent) {
    event.preventDefault()
    setBusy(true)
    try {
      onConnect((await createCompany(adminKey, name)).apiKey)
    } catch (error) {
      setProblem((error as Error).message)
      setBusy(false)
    }
  }

  return (
    <main className="connect">
      <h1>Payment ledger</h1>
      <p>Take test payments, break them on purpose, and watch the books stay balanced.</p>
      {problem && (
        <p className="notice bad" role="alert">
          {problem}
        </p>
      )}

      <form onSubmit={create}>
        <h2>Start a new test company</h2>
        <label>
          Company name
          <input value={name} onChange={(e) => setName(e.target.value)} required maxLength={100} />
        </label>
        <label>
          Admin key
          <input type="password" value={adminKey} onChange={(e) => setAdminKey(e.target.value)} required />
          <small>The APP_ADMIN_KEY the server was started with.</small>
        </label>
        <button disabled={busy}>Create company</button>
      </form>

      <form
        onSubmit={(event) => {
          event.preventDefault()
          onConnect(apiKey.trim())
        }}
      >
        <h2>Open an existing one</h2>
        <label>
          API key
          <input type="password" value={apiKey} onChange={(e) => setApiKey(e.target.value)} required />
        </label>
        <button className="quiet">Open company</button>
      </form>
    </main>
  )
}
