import { test } from 'node:test'
import assert from 'node:assert/strict'
import { fetchAllPages, fetchPagesFrom, mergeLoadedPages } from '../src/api/pagination.js'

function pagedSource(total, { failOnce = [] } = {}) {
  const calls = []
  const failures = new Set(failOnce)
  const fetchPage = async (page, size) => {
    calls.push({ page, size })
    if (failures.delete(page)) throw Object.assign(new Error('network'), { response: { data: { message: '일시 오류' } } })
    const start = page * size
    const content = Array.from({ length: Math.max(0, Math.min(size, total - start)) }, (_, i) => ({ id: start + i }))
    return { content, page, size, last: start + size >= total }
  }
  return { fetchPage, calls }
}

const keyOf = (item) => item.id

test('최대 페이지 크기를 넘는 목록을 마지막 페이지까지 모두 읽는다', async () => {
  const { fetchPage, calls } = pagedSource(250)
  const items = await fetchAllPages(fetchPage)
  assert.equal(items.length, 250)
  assert.equal(items[100].id, 100)
  assert.deepEqual(calls.map((call) => call.page), [0, 1, 2])
  assert.ok(calls.every((call) => call.size === 100))
})

test('한 페이지 안에 끝나는 목록은 한 번만 요청한다', async () => {
  const { fetchPage, calls } = pagedSource(3)
  assert.equal((await fetchAllPages(fetchPage)).length, 3)
  assert.equal(calls.length, 1)
})

test('읽는 도중 페이지 경계가 밀려 겹친 항목은 keyOf로 한 번만 담는다', async () => {
  const pages = [
    { content: [{ id: 3 }, { id: 2 }], last: false },
    { content: [{ id: 2 }, { id: 1 }], last: true },
  ]
  const items = await fetchAllPages(async (page) => pages[page], { size: 2, keyOf })
  assert.deepEqual(items.map((item) => item.id), [3, 2, 1])
})

test('last가 없는 응답이나 빈 페이지에서 멈춘다', async () => {
  assert.deepEqual(await fetchAllPages(async () => ({ content: [{ id: 1 }] })), [{ id: 1 }])
  assert.deepEqual(await fetchAllPages(async () => ({ content: [], last: false })), [])
})

test('fetchAllPages는 페이지 요청이 실패하면 오류를 그대로 전달한다', async () => {
  const failure = new Error('network')
  await assert.rejects(fetchAllPages(async (page) => {
    if (page === 1) throw failure
    return { content: [{ id: 0 }], last: false }
  }), failure)
})

test('뒤 페이지가 실패해도 받은 항목과 다시 시작할 페이지를 돌려준다', async () => {
  const { fetchPage } = pagedSource(250, { failOnce: [1] })
  const result = await fetchPagesFrom(fetchPage, { keyOf })
  assert.equal(result.items.length, 100)
  assert.equal(result.nextPage, 1)
  assert.equal(result.error.response.data.message, '일시 오류')
})

test('실패한 페이지부터 이어 읽으면 기존 항목 뒤에 나머지가 붙는다', async () => {
  const { fetchPage, calls } = pagedSource(250, { failOnce: [1] })
  const first = await fetchPagesFrom(fetchPage, { keyOf })
  const shown = mergeLoadedPages([], first, { append: false })
  assert.equal(shown.items.length, 100)
  assert.deepEqual(shown.retry, { page: 1, append: true })

  const rest = await fetchPagesFrom(fetchPage, { startPage: shown.retry.page, keyOf, knownKeys: shown.items.map(keyOf) })
  const completed = mergeLoadedPages(shown.items, rest, { append: shown.retry.append })
  assert.equal(completed.items.length, 250)
  assert.deepEqual(completed.items.map(keyOf), Array.from({ length: 250 }, (_, i) => i))
  assert.equal(completed.retry, null)
  assert.deepEqual(calls.map((call) => call.page), [0, 1, 1, 2])
})

test('이어 읽기에서 이미 화면에 있는 항목은 다시 담지 않는다', async () => {
  const pages = [{ content: [{ id: 3 }, { id: 2 }], last: false }, { content: [{ id: 2 }, { id: 1 }], last: true }]
  const rest = await fetchPagesFrom(async (page) => pages[page], { startPage: 1, size: 2, keyOf, knownKeys: [3, 2] })
  assert.deepEqual(rest.items.map(keyOf), [1])
})

test('이어 읽기도 다시 실패하면 그때까지 받은 항목을 유지하고 그 페이지를 다시 가리킨다', async () => {
  const { fetchPage } = pagedSource(350, { failOnce: [1, 2] })
  const first = mergeLoadedPages([], await fetchPagesFrom(fetchPage, { keyOf }), { append: false })
  const second = mergeLoadedPages(first.items,
    await fetchPagesFrom(fetchPage, { startPage: 1, keyOf, knownKeys: first.items.map(keyOf) }), { append: true })
  assert.equal(second.items.length, 200)
  assert.deepEqual(second.retry, { page: 2, append: true })
})

test('첫 페이지부터 실패하면 목록이 비고 처음부터 다시 불러온다', async () => {
  const { fetchPage } = pagedSource(10, { failOnce: [0] })
  const result = mergeLoadedPages([], await fetchPagesFrom(fetchPage, { keyOf }), { append: false })
  assert.deepEqual(result, { items: [], retry: { page: 0, append: false }, stale: false })
})

test('갱신이 첫 페이지부터 실패하면 기존 목록을 유지하고 오래된 목록으로 표시한다', async () => {
  const current = [{ id: 7 }, { id: 8 }]
  const { fetchPage } = pagedSource(10, { failOnce: [0] })
  const result = mergeLoadedPages(current, await fetchPagesFrom(fetchPage, { keyOf }), { append: false })
  assert.equal(result.items, current)
  assert.equal(result.stale, true)
  assert.deepEqual(result.retry, { page: 0, append: false })
})

test('갱신이 성공하면 기존 목록을 새 목록으로 바꾼다', async () => {
  const { fetchPage } = pagedSource(2)
  const result = mergeLoadedPages([{ id: 99 }], await fetchPagesFrom(fetchPage, { keyOf }), { append: false })
  assert.deepEqual(result, { items: [{ id: 0 }, { id: 1 }], retry: null, stale: false })
})
