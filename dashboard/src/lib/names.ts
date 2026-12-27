const NAMES: Record<string, string> = {
  'gateway:clearing': 'Held by the gateway',
  'income:fees': 'Our fees',
  'refunds:pending': 'Refunds on the way',
  'payouts:in_transit': 'Payouts on the way',
  'bank:escrow': 'In the bank',
}

export function accountName(code: string): string {
  if (code.startsWith('merchant:')) return `Owed to ${code.slice('merchant:'.length)}`
  return NAMES[code] ?? code
}

export function time(iso: string): string {
  return new Date(iso).toLocaleTimeString('en-IN', { hour: '2-digit', minute: '2-digit', second: '2-digit' })
}

export function short(id: string): string {
  return id.slice(0, 8)
}
