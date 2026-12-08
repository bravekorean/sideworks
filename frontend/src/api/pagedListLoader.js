import { mergeLoadedPages } from './pagination.js'

/**
 * 페이지로 나뉜 선택 목록을 화면 밖에서 불러오고 상태({ items, retry, message })를 관리한다.
 *
 * - 나중에 시작한 요청만 반영한다. 늦게 도착한 이전 응답은 버린다.
 * - 응답은 "반영하는 시점의 최신 목록"에 합친다. 요청을 시작할 때 캡처한 목록으로 되돌리지 않는다.
 *   (예: 템플릿 적용을 기다리는 사이 이어 읽기로 목록이 늘었는데, 적용 실패 뒤 갱신이 첫 페이지부터 실패해도 늘어난 목록을 유지)
 *
 * @param fetchPages (startPage, knownItems) => Promise<{ items, nextPage, error }>  (pagination.fetchPagesFrom 형태)
 * @param describeFailure ({ error, stale, count }) => string  실패 안내 문구
 */
export function createPagedListLoader(fetchPages, describeFailure) {
  let state = { items: [], retry: null, message: '' }
  let sequence = 0
  const listeners = new Set()

  const publish = (next) => {
    state = next
    listeners.forEach((listener) => listener(state))
  }

  return {
    getState: () => state,
    subscribe(listener) {
      listeners.add(listener)
      return () => listeners.delete(listener)
    },
    // 진행 중인 요청의 결과를 모두 버린다(화면 정리 등).
    cancel() {
      sequence += 1
    },
    // 반영했으면 true, 더 나중 요청에 밀려 버렸으면 false.
    async load({ page = 0, append = false } = {}) {
      const requestId = ++sequence
      const result = await fetchPages(page, append ? state.items : [])
      if (requestId !== sequence) return false
      const merged = mergeLoadedPages(state.items, result, { append })
      publish({
        items: merged.items,
        retry: merged.retry,
        message: result.error ? describeFailure({ error: result.error, stale: merged.stale, count: merged.items.length }) : '',
      })
      return true
    },
  }
}
