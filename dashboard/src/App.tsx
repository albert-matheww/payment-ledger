import { useState } from 'react'
import { Connect } from './Connect.tsx'
import { Dashboard } from './Dashboard.tsx'

// Kept for this browser tab only. Storage can be blocked, so never rely on it.
function remembered(): string | null {
  try {
    return sessionStorage.getItem('apiKey')
  } catch {
    return null
  }
}

function remember(key: string | null) {
  try {
    if (key) sessionStorage.setItem('apiKey', key)
    else sessionStorage.removeItem('apiKey')
  } catch {
    // Signing in still works; a reload will just ask again.
  }
}

export function App() {
  const [apiKey, setApiKey] = useState(remembered)
  const [reason, setReason] = useState('')

  function signIn(key: string | null, why = '') {
    remember(key)
    setApiKey(key)
    setReason(why)
  }

  return (
    <>
      <p className="test-mode">Test mode. No real money moves.</p>
      {apiKey ? (
        <Dashboard key={apiKey} apiKey={apiKey} onSignOut={(why) => signIn(null, why)} />
      ) : (
        <Connect reason={reason} onConnect={(key) => signIn(key)} />
      )}
    </>
  )
}
