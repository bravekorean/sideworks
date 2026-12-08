// 페이지 응답(PageResponse)을 마지막 페이지까지 이어서 읽는다.
// 서버의 최대 페이지 크기(100)를 넘는 목록을 한 번에 보여 줘야 하는 화면에서 쓴다.
export const MAX_PAGE_SIZE = 100
const MAX_PAGES = 100

/**
 * startPage부터 마지막 페이지까지 읽는다. 중간 페이지가 실패해도 예외를 던지지 않고,
 * 그때까지 받은 항목과 다시 시작할 페이지(nextPage)를 돌려준다. 모두 읽으면 nextPage는 null이다.
 * 읽는 도중 항목이 추가·삭제되면 페이지 경계가 밀려 같은 항목이 두 번 올 수 있어 keyOf로 중복을 거른다.
 * knownKeys는 이미 화면에 있는 항목의 키로, 이어 읽기에서 겹친 항목을 거르는 데 쓴다.
 */
export async function fetchPagesFrom(fetchPage, { startPage = 0, size = MAX_PAGE_SIZE, keyOf, knownKeys = [] } = {}) {
  const items = []
  const seen = new Set(knownKeys)
  for (let page = startPage; page < startPage + MAX_PAGES; page += 1) {
    let response
    try {
      response = await fetchPage(page, size)
    } catch (error) {
      return { items, nextPage: page, error }
    }
    const content = response?.content ?? []
    for (const item of content) {
      if (keyOf) {
        const key = keyOf(item)
        if (seen.has(key)) continue
        seen.add(key)
      }
      items.push(item)
    }
    if (response?.last !== false || content.length === 0) return { items, nextPage: null, error: null }
  }
  return {
    items,
    nextPage: startPage + MAX_PAGES,
    error: new Error(`한 번에 ${MAX_PAGES * size}건까지 불러옵니다. 나머지는 다시 불러오기로 이어 받을 수 있습니다.`),
  }
}

// 모두 읽거나 실패하면 예외를 던진다. 일부라도 보여 줘야 하는 화면은 fetchPagesFrom을 쓴다.
export async function fetchAllPages(fetchPage, options) {
  const result = await fetchPagesFrom(fetchPage, options)
  if (result.error) throw result.error
  return result.items
}

/**
 * fetchPagesFrom 결과를 화면 목록에 반영한다.
 * - append: 실패한 페이지부터 이어 읽은 결과라 기존 목록 뒤에 붙인다.
 * - 새로 읽기(append=false)에서 첫 페이지부터 실패하면 기존 목록을 유지하고 stale로 표시한다.
 * retry는 다시 불러올 위치이며, 모두 읽었으면 null이다.
 */
export function mergeLoadedPages(current, result, { append = false } = {}) {
  if (!result.error) {
    return { items: append ? [...current, ...result.items] : result.items, retry: null, stale: false }
  }
  if (!append && result.items.length === 0 && result.nextPage === 0 && current.length > 0) {
    return { items: current, retry: { page: 0, append: false }, stale: true }
  }
  return {
    items: append ? [...current, ...result.items] : result.items,
    retry: { page: result.nextPage, append: result.nextPage > 0 || append },
    stale: false,
  }
}
