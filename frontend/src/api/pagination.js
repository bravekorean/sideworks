// 페이지 응답(PageResponse)을 마지막 페이지까지 이어서 읽는다.
// 서버의 최대 페이지 크기(100)를 넘는 목록을 한 번에 보여 줘야 하는 화면에서 쓴다.
export const MAX_PAGE_SIZE = 100
const MAX_PAGES = 100

// 읽는 도중 항목이 추가·삭제되면 페이지 경계가 밀려 같은 항목이 두 번 올 수 있어 keyOf로 중복을 거른다.
export async function fetchAllPages(fetchPage, { size = MAX_PAGE_SIZE, keyOf } = {}) {
  const items = []
  const seen = new Set()
  for (let page = 0; page < MAX_PAGES; page += 1) {
    const response = await fetchPage(page, size)
    const content = response?.content ?? []
    for (const item of content) {
      if (keyOf) {
        const key = keyOf(item)
        if (seen.has(key)) continue
        seen.add(key)
      }
      items.push(item)
    }
    if (response?.last !== false || content.length === 0) return items
  }
  throw new Error(`목록이 ${MAX_PAGES * size}건을 넘어 모두 불러오지 못했습니다.`)
}
