import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createPagedListLoader } from '../src/api/pagedListLoader.js'
import { fetchPagesFrom } from '../src/api/pagination.js'

const keyOf = (item) => item.id
const failure = (message) => Object.assign(new Error(message), { response: { data: { message } } })
const describe = ({ error, stale, count }) => `${error.message}|stale=${stale}|count=${count}`

// 페이지 요청마다 응답 시점을 테스트가 정한다.
function controlledSource(total) {
  const pending = []
  const fetchPage = (page, size) => new Promise((resolve, reject) => {
    pending.push({
      page,
      succeed: () => {
        const start = page * size
        const content = Array.from({ length: Math.max(0, Math.min(size, total - start)) }, (_, i) => ({ id: start + i }))
        resolve({ content, last: start + size >= total })
      },
      fail: (message) => reject(failure(message)),
    })
  })
  const fetchPages = (startPage, known) => fetchPagesFrom(fetchPage, { startPage, keyOf, knownKeys: known.map(keyOf) })
  const next = async (page) => {
    for (let i = 0; i < 20; i += 1) {
      const index = pending.findIndex((request) => request.page === page)
      if (index >= 0) return pending.splice(index, 1)[0]
      await new Promise((resolve) => setImmediate(resolve))
    }
    throw new Error(`page ${page} 요청이 없습니다`)
  }
  return { fetchPages, next }
}

test('적용 실패 뒤 갱신이 첫 페이지부터 실패해도 그사이 성공한 이어 읽기 결과를 유지한다', async () => {
  const source = controlledSource(250)
  const loader = createPagedListLoader(source.fetchPages, describe)

  // 처음 읽기: 1페이지 성공, 2페이지 실패 → 100개 표시
  const initial = loader.load({ page: 0, append: false })
  ;(await source.next(0)).succeed()
  ;(await source.next(1)).fail('일시 오류')
  await initial
  assert.equal(loader.getState().items.length, 100)
  assert.deepEqual(loader.getState().retry, { page: 1, append: true })

  // 이 시점(100개)에 템플릿 적용을 시작했고, 응답을 기다리는 동안 사용자가 이어 읽기로 나머지를 받는다.
  const retry = loader.load(loader.getState().retry)
  ;(await source.next(1)).succeed()
  ;(await source.next(2)).succeed()
  assert.equal(await retry, true)
  assert.equal(loader.getState().items.length, 250)
  assert.equal(loader.getState().retry, null)

  // 뒤늦게 적용이 실패해 목록 갱신을 시작하고, 갱신은 첫 페이지부터 실패한다.
  const refresh = loader.load({ page: 0, append: false })
  ;(await source.next(0)).fail('갱신 실패')
  assert.equal(await refresh, true)

  const state = loader.getState()
  assert.equal(state.items.length, 250, '적용 시작 때의 100개로 되돌아가면 안 된다')
  assert.deepEqual(state.retry, { page: 0, append: false })
  assert.equal(state.message, '갱신 실패|stale=true|count=250')
})

test('나중에 시작한 요청이 있으면 먼저 시작한 요청의 응답은 버린다', async () => {
  const source = controlledSource(150)
  const loader = createPagedListLoader(source.fetchPages, describe)

  const older = loader.load({ page: 0, append: false })
  const newer = loader.load({ page: 0, append: false })
  const [olderFirst, newerFirst] = [await source.next(0), await source.next(0)]
  newerFirst.succeed()
  ;(await source.next(1)).succeed()
  assert.equal(await newer, true)
  olderFirst.fail('늦은 실패')
  assert.equal(await older, false)

  assert.equal(loader.getState().items.length, 150)
  assert.equal(loader.getState().message, '')
})

test('cancel 뒤 도착한 응답은 반영하지 않고 구독자에게 알리지 않는다', async () => {
  const source = controlledSource(10)
  const loader = createPagedListLoader(source.fetchPages, describe)
  const seen = []
  const unsubscribe = loader.subscribe((state) => seen.push(state.items.length))

  const load = loader.load()
  loader.cancel()
  ;(await source.next(0)).succeed()
  assert.equal(await load, false)
  assert.deepEqual(seen, [])
  assert.deepEqual(loader.getState().items, [])
  unsubscribe()
})

test('갱신이 성공하면 최신 목록으로 바꾸고 안내를 지운다', async () => {
  const source = controlledSource(3)
  const loader = createPagedListLoader(source.fetchPages, describe)
  const first = loader.load()
  ;(await source.next(0)).fail('첫 실패')
  await first
  assert.equal(loader.getState().message, '첫 실패|stale=false|count=0')

  const again = loader.load(loader.getState().retry)
  ;(await source.next(0)).succeed()
  await again
  assert.deepEqual(loader.getState(), { items: [{ id: 0 }, { id: 1 }, { id: 2 }], retry: null, message: '' })
})
