import apiClient from './apiClient'
import { fetchAllPages } from './pagination'

export async function getAvailableTemplates(page = 0, size = 30) {
  const response = await apiClient.get('/approval-templates', { params: { page, size } })
  return response.data
}

// 상신 화면의 템플릿 선택 목록은 페이지 없이 보여 주므로 모든 페이지를 읽는다.
export function getAllAvailableTemplates() {
  return fetchAllPages(getAvailableTemplates, { keyOf: (template) => template.approvalTemplateId })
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
