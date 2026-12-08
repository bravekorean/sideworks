import { test } from 'node:test'
import assert from 'node:assert/strict'
import { fetchAllPages } from '../src/api/pagination.js'

function pagedSource(total, pageSize) {
  const calls = []
  const fetchPage = async (page, size) => {
    calls.push({ page, size })
    const start = page * size
    const content = Array.from({ length: Math.max(0, Math.min(size, total - start)) }, (_, i) => ({ id: start + i }))
    return { content, page, size, last: start + size >= total }
  }
  return { fetchPage, calls }
}

test('최대 페이지 크기를 넘는 목록을 마지막 페이지까지 모두 읽는다', async () => {
  const { fetchPage, calls } = pagedSource(250, 100)
  const items = await fetchAllPages(fetchPage)
  assert.equal(items.length, 250)
  assert.equal(items[100].id, 100)
  assert.deepEqual(calls.map((call) => call.page), [0, 1, 2])
  assert.ok(calls.every((call) => call.size === 100))
})

test('한 페이지 안에 끝나는 목록은 한 번만 요청한다', async () => {
  const { fetchPage, calls } = pagedSource(3, 100)
  assert.equal((await fetchAllPages(fetchPage)).length, 3)
  assert.equal(calls.length, 1)
})

test('읽는 도중 페이지 경계가 밀려 겹친 항목은 keyOf로 한 번만 담는다', async () => {
  const pages = [
    { content: [{ id: 3 }, { id: 2 }], last: false },
    { content: [{ id: 2 }, { id: 1 }], last: true },
  ]
  const items = await fetchAllPages(async (page) => pages[page], { size: 2, keyOf: (item) => item.id })
  assert.deepEqual(items.map((item) => item.id), [3, 2, 1])
})

test('last가 없는 응답이나 빈 페이지에서 멈춘다', async () => {
  assert.deepEqual(await fetchAllPages(async () => ({ content: [{ id: 1 }] })), [{ id: 1 }])
  assert.deepEqual(await fetchAllPages(async () => ({ content: [], last: false })), [])
})

test('페이지 요청이 실패하면 오류를 그대로 전달한다', async () => {
  const failure = new Error('network')
  await assert.rejects(fetchAllPages(async (page) => {
    if (page === 1) throw failure
    return { content: [{ id: 0 }], last: false }
  }), failure)
})
