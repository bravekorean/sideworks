import apiClient from './apiClient'
import { fetchPagesFrom } from './pagination'

export async function getAvailableTemplates(page = 0, size = 30) {
  const response = await apiClient.get('/approval-templates', { params: { page, size } })
  return response.data
}

export const templateKey = (template) => template.approvalTemplateId

// 상신 화면의 템플릿 선택 목록은 페이지 없이 보여 주므로 startPage부터 모든 페이지를 읽는다.
// 중간 페이지가 실패하면 받은 템플릿과 다시 시작할 페이지를 돌려준다(fetchPagesFrom).
export function getAvailableTemplatePages(startPage = 0, knownTemplates = []) {
  return fetchPagesFrom(getAvailableTemplates, {
    startPage, keyOf: templateKey, knownKeys: knownTemplates.map(templateKey),
  })
}

export async function getManagedTemplates(page = 0, size = 30) {
  const response = await apiClient.get('/approval-templates/manage', { params: { page, size } })
  return response.data
}

export async function getTemplateDepartments() {
  const response = await apiClient.get('/approval-templates/manage/departments')
  return response.data
}

export async function getTemplateMembers(scope, departmentId, page = 0, size = 100, reference = false) {
  const response = await apiClient.get('/approval-templates/manage/members', {
    params: { scope, departmentId: scope === 'DEPARTMENT' ? departmentId : undefined, page, size, reference },
  })
  return response.data
}

export async function resolveTemplate(id) {
  const response = await apiClient.post(`/approval-templates/${id}/resolve`)
  return response.data
}

export async function createTemplate(request) {
  const response = await apiClient.post('/approval-templates', request)
  return response.data
}

export async function updateTemplate(id, request) {
  const response = await apiClient.put(`/approval-templates/${id}`, request)
  return response.data
}

export async function deleteTemplate(id, version) {
  await apiClient.delete(`/approval-templates/${id}`, { params: { version } })
}
