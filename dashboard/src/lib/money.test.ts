import assert from 'node:assert/strict'
import { test } from 'node:test'
import { formatPaise, parseRupees } from './money.ts'

test('reads rupees as exact paise', () => {
  assert.equal(parseRupees('1'), 100)
  assert.equal(parseRupees('0.29'), 29)
  assert.equal(parseRupees('1,234.5'), 123450)
  assert.equal(parseRupees(' 500000.00 '), 50000000)
})

test('refuses what is not an amount', () => {
  for (const text of ['', '-1', '1.234', 'ten', '1e3', '.5']) {
    assert.equal(parseRupees(text), null, text)
  }
})

test('writes paise with Indian grouping', () => {
  assert.equal(formatPaise(12345678), '1,23,456.78')
  assert.equal(formatPaise(5), '0.05')
  assert.equal(formatPaise(-200), '-2.00')
})
