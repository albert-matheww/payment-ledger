export type Payment = {
  id: string
  merchant: string
  amount: number
  fee: number
  status: 'PENDING' | 'SUCCEEDED' | 'FAILED' | 'EXPIRED'
  failureReason: string | null
  gateway: 'mock' | 'razorpay'
  orderRef: string | null
  createdAt: string
  refunded: number
}
export type PaymentView = { payment: Payment; checkoutKey: string | null }
export type Account = { code: string; type: string; balance: number }
export type Entry = {
  id: number
  kind: string
  description: string
  at: string
  lines: { account: string; amount: number }[]
}
export type Refund = {
  id: string
  paymentId: string
  amount: number
  feeShare: number
  status: 'PENDING' | 'PROCESSED' | 'FAILED'
  gatewayRef: string | null
  createdAt: string
}
export type Payout = {
  id: string
  merchant: string
  amount: number
  status: 'PROCESSING' | 'PROCESSED' | 'REJECTED'
  createdAt: string
}
export type GatewayReport = {
  lines: { orderRef: string; paymentRef: string; amount: number }[]
  refunds: { refundRef: string; amount: number }[]
}
export type Reconciliation = {
  reportId: string
  status: 'CLOSED' | 'BLOCKED'
  matched: number
  total: number
  exceptions: { ref: string; problem: string; reported: number; recorded: number | null }[]
  awaitingSettlement: string[]
}

export class ApiError extends Error {
  status: number
  code: string

  constructor(status: number, code: string, message: string) {
    super(message)
    this.status = status
    this.code = code
  }
}

export type Reply<T> = { data: T; replayed: boolean }

async function send<T>(method: string, path: string, headers: Record<string, string>, body?: unknown): Promise<Reply<T>> {
  let response: Response
  try {
    response = await fetch(path, {
      method,
      headers: body === undefined ? headers : { ...headers, 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
    })
  } catch {
    throw new ApiError(0, 'unreachable', 'The server did not answer. Check that it is running, then try again.')
  }
  const text = await response.text()
  let data: any = null
  try {
    data = text ? JSON.parse(text) : null
  } catch {
    // An error page that is not JSON; the status says enough.
  }
  if (!response.ok) {
    throw new ApiError(response.status, data?.error ?? 'error', data?.message ?? `The server answered ${response.status}.`)
  }
  return { data: data as T, replayed: response.headers.get('Idempotent-Replayed') === 'true' }
}

export function client(apiKey: string) {
  const auth = { Authorization: `Bearer ${apiKey}` }
  return {
    get: <T>(path: string) => send<T>('GET', path, auth).then((reply) => reply.data),
    post: <T>(path: string, body: unknown, idempotencyKey?: string) =>
      send<T>('POST', path, idempotencyKey ? { ...auth, 'Idempotency-Key': idempotencyKey } : auth, body),
  }
}

export type Client = ReturnType<typeof client>

export function createCompany(adminKey: string, name: string) {
  return send<{ apiKey: string }>('POST', '/admin/tenants', { 'X-Admin-Key': adminKey }, { name }).then(
    (reply) => reply.data,
  )
}

/** Plays the customer or the gateway. Exists only for the mock gateway. */
export function mockGateway(path: string, scenario: string) {
  return send<unknown>('POST', `/mock-gateway/${path}`, {}, { scenario })
}

/** A fresh idempotency key. Works on plain http too, unlike randomUUID. */
export function newKey(): string {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('')
}
