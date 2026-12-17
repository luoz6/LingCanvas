import { test } from 'node:test'
import assert from 'node:assert/strict'
import { account, advance, submit, settle, countdown } from './src/model.js'

const task = () => ({ id: '001', time: 1000, mode: '正常', points: 10 })
function paid() {
  const a = account()
  a.orders.push({ id: 'p', points: 100, status: '确认到账中', changed: 100 })
  advance(a, 2299)
  assert.equal(a.balance, 0)
  advance(a, 2300)
  advance(a, 2350)
  assert.equal(a.balance, 100)
  return a
}

test('0 → 100 → 90，重放请求和刷新都不会重复扣除', () => {
  const a = account()
  assert.equal(submit(a, task()), false)
  const b = paid()
  assert.ok(submit(b, task()))
  assert.equal(submit(b, task()), false)
  assert.deepEqual([b.balance, b.frozen, b.spent], [90, 10, 0])
  const restored = structuredClone(b)
  advance(restored, 6500)
  assert.equal(restored.tasks[0].status, '正在保存')
  advance(restored, 7600)
  advance(restored, 8200)
  assert.deepEqual([restored.balance, restored.frozen, restored.spent], [90, 0, 10])
  assert.deepEqual(
    restored.ledger.map((l) => l.kind),
    ['消费', '冻结', '到账'],
  )
})
for (const mode of ['取消', '失败', '核对中']) {
  test(mode + ' 后只解冻一次', () => {
    const a = paid(),
      t = { ...task(), mode }
    submit(a, t)
    if (mode === '取消') settle(a, t, '已取消', 2000)
    advance(a, 8000)
    if (mode === '核对中') {
      assert.equal(a.frozen, 10)
      settle(a, t, '生成失败', 8500)
    }
    settle(a, t, '生成失败', 9000)
    assert.deepEqual([a.balance, a.frozen, a.spent], [100, 0, 0])
    assert.equal(a.ledger.length, 3)
  })
}
test('过期后确认关闭，迟到支付继续到账', () => {
  for (const mode of ['快速过期', '迟到支付']) {
    const a = account()
    const o = { id: 'o', mode, points: 100, time: 0, expires: 10000, status: '建单中' }
    a.orders.push(o)
    advance(a, 1400)
    assert.equal(o.status, '等待付款')
    assert.equal(countdown(o.expires - 1400), '00:09')
    advance(a, 10000)
    assert.equal(o.status, '确认关闭中')
    advance(a, 11600)
    assert.equal(a.balance, 0)
    advance(a, 13800)
    assert.equal(a.balance, mode === '迟到支付' ? 100 : 0)
  }
})
