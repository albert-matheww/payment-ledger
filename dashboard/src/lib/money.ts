// Money is a whole number of paise everywhere. Rupees exist only on screen,
// and are read from text without ever passing through a floating point number.

/** "1,234.5" becomes 123450. Returns null for anything that is not an amount. */
export function parseRupees(text: string): number | null {
  const match = /^(\d{1,9})(?:\.(\d{1,2}))?$/.exec(text.trim().replaceAll(',', ''))
  if (!match) return null
  return Number(match[1]) * 100 + Number((match[2] ?? '').padEnd(2, '0'))
}

const grouped = new Intl.NumberFormat('en-IN')

/** 12345678 becomes "1,23,456.78". */
export function formatPaise(paise: number): string {
  const sign = paise < 0 ? '-' : ''
  const whole = Math.abs(paise)
  const fraction = String(whole % 100).padStart(2, '0')
  return `${sign}${grouped.format(Math.floor(whole / 100))}.${fraction}`
}
