import request from '../utils/request'
import { STORAGE_KEYS } from '../constants'

const unwrap = res => res?.data ?? res

export const kbApi = {
  list: params => request.get('/knowledge-bases', { params }),
  get: id => request.get(`/knowledge-bases/${encodeURIComponent(id)}`),
  create: body => request.post('/knowledge-bases', body),
  update: (id, body) => request.put(`/knowledge-bases/${encodeURIComponent(id)}`, body),
  remove: id => request.delete(`/knowledge-bases/${encodeURIComponent(id)}`),
  documents: id => request.get(`/knowledge-bases/${encodeURIComponent(id)}/documents`),
  markReindexed: id => request.post(`/knowledge-bases/${encodeURIComponent(id)}/reindex-complete`),
  permissions: id => request.get(`/knowledge-bases/${encodeURIComponent(id)}/permissions`),
  grantPermission: (id, body) => request.post(`/knowledge-bases/${encodeURIComponent(id)}/permissions`, body),
  revokePermission: (id, permId) => request.delete(`/knowledge-bases/${encodeURIComponent(id)}/permissions/${encodeURIComponent(permId)}`),
  savePermissionsBatch: (id, body) => request.put(`/knowledge-bases/${encodeURIComponent(id)}/permissions/batch`, body),
  updateRoles: (id, body) => request.put(`/knowledge-bases/${encodeURIComponent(id)}/roles`, body)
}

export const kbFolderApi = {
  list: kbId => request.get(`/knowledge-bases/${encodeURIComponent(kbId)}/folders`),
  create: (kbId, body) => request.post(`/knowledge-bases/${encodeURIComponent(kbId)}/folders`, body),
  update: (kbId, folderId, body) => request.put(`/knowledge-bases/${encodeURIComponent(kbId)}/folders/${encodeURIComponent(folderId)}`, body),
  remove: (kbId, folderId) => request.delete(`/knowledge-bases/${encodeURIComponent(kbId)}/folders/${encodeURIComponent(folderId)}`),
  permissions: (kbId, folderId) => request.get(`/knowledge-bases/${encodeURIComponent(kbId)}/folders/${encodeURIComponent(folderId)}/permissions`),
  savePermissionsBatch: (kbId, folderId, body) => request.put(`/knowledge-bases/${encodeURIComponent(kbId)}/folders/${encodeURIComponent(folderId)}/permissions/batch`, body),
  ensure: (kbId, body) => request.post(`/knowledge-bases/${encodeURIComponent(kbId)}/folders/ensure`, body),
  moveDocument: (kbId, docId, folderId) => request.put(`/knowledge-bases/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(docId)}/folder`, { folderId: folderId || '' })
}

export const deptApi = {
  list: () => request.get('/departments'),
  users: () => request.get('/departments/users'),
  create: body => request.post('/departments', body),
  update: (id, body) => request.put(`/departments/${encodeURIComponent(id)}`, body),
  remove: id => request.delete(`/departments/${encodeURIComponent(id)}`),
  assignUser: (userId, deptId) => request.put(`/departments/users/${encodeURIComponent(userId)}`, { deptId })
}

export const kbChatApi = {
  conversations: () => request.get('/ai/kb-chat/conversations'),
  messages: id => request.get(`/ai/kb-chat/conversations/${encodeURIComponent(id)}/messages`),
  remove: id => request.delete(`/ai/kb-chat/conversations/${encodeURIComponent(id)}`),
  ask: body => request.post('/ai/kb-chat/ask', body),
  async askStream(body, { onMeta, onDelta, onDone, onError } = {}) {
    const token = localStorage.getItem(STORAGE_KEYS.ACCESS_TOKEN)
    const response = await fetch('/api/ai/kb-chat/ask/stream', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...(token ? { Authorization: `Bearer ${token}` } : {})
      },
      body: JSON.stringify(body)
    })
    if (!response.ok || !response.body) {
      throw new Error(`流式请求失败 (HTTP ${response.status})`)
    }
    const reader = response.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''
    let eventName = 'message'
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const lines = buffer.split(/\r?\n/)
      buffer = lines.pop() || ''
      for (const rawLine of lines) {
        const line = rawLine.trim()
        if (!line) {
          eventName = 'message'
          continue
        }
        if (line.startsWith('event:')) {
          eventName = line.slice(6).trim()
        } else if (line.startsWith('data:')) {
          const raw = line.slice(5).trim()
          let payload = raw
          try { payload = JSON.parse(raw) } catch (_) { /* plain text */ }
          if (eventName === 'meta') onMeta?.(payload)
          else if (eventName === 'delta') onDelta?.(payload)
          else if (eventName === 'done') onDone?.(payload)
          else if (eventName === 'error') onError?.(payload)
        }
      }
    }
  }
}

export const governanceApi = {
  ledger: params => request.get('/governance/ledger', { params }),
  backfill: () => request.post('/governance/ledger/backfill'),
  get: id => request.get(`/governance/documents/${encodeURIComponent(id)}`),
  update: (id, body) => request.put(`/governance/documents/${encodeURIComponent(id)}`, body),
  transition: (id, body) => request.post(`/governance/documents/${encodeURIComponent(id)}/transition`, body),
  batchTransition: body => request.post('/governance/documents/batch-transition', body),
  batchOwner: body => request.post('/governance/documents/batch-owner', body),
  folderApprovals: params => request.get('/governance/folder-approvals', { params }),
  batchDecideFolderApprovals: body => request.post('/governance/folder-approvals/batch-decide', body),
  users: () => request.get('/governance/users')
}

export const pageAclApi = {
  my: () => request.get('/governance/page-acl/my'),
  getPolicy: () => request.get('/governance/page-acl/policy'),
  savePolicy: body => request.put('/governance/page-acl/policy', body)
}

export const glossaryApi = {
  list: () => request.get('/ai/glossary'),
  save: body => request.post('/ai/glossary', body),
  remove: id => request.delete(`/ai/glossary/${encodeURIComponent(id)}`)
}

export const auditApi = {
  logs: params => request.get('/audit/logs', { params })
}

export const monitorApi = {
  summary: (days = 7) => request.get('/ai/monitor/summary', { params: { days } }),
  traces: (limit = 50) => request.get('/ai/monitor/traces', { params: { limit } }),
  trace: id => request.get(`/ai/monitor/traces/${encodeURIComponent(id)}`),
  roi: (days = 30) => request.get('/ai/monitor/roi', { params: { days } }),
  saveDeptBudget: (deptId, body) => request.put(`/ai/monitor/dept-budgets/${encodeURIComponent(deptId)}`, body),
  evalSuites: () => request.get('/ai/monitor/eval/suites'),
  saveEvalSuite: body => request.post('/ai/monitor/eval/suites', body),
  deleteEvalSuite: id => request.delete(`/ai/monitor/eval/suites/${encodeURIComponent(id)}`),
  runEvalSuite: (id, body) => request.post(`/ai/monitor/eval/suites/${encodeURIComponent(id)}/run`, body, { timeout: 120000 }),
  evalRuns: (params = {}) => request.get('/ai/monitor/eval/runs', { params }),
  evalSchedules: () => request.get('/ai/monitor/eval/schedules'),
  saveEvalSchedule: (suiteId, body) => request.put(`/ai/monitor/eval/schedules/${encodeURIComponent(suiteId)}`, body),
  triggerEvalSchedule: suiteId => request.post(`/ai/monitor/eval/schedules/${encodeURIComponent(suiteId)}/trigger`, {}, { timeout: 120000 }),
  opsHealth: (params = {}) => request.get('/ai/monitor/ops-health', { params })
}

export const hybridApi = {
  getConfig: () => request.get('/ai/hybrid/config'),
  updateConfig: body => request.put('/ai/hybrid/config', body),
  testLocal: () => request.post('/ai/hybrid/test-local'),
  purgeCloud: kbId => request.post(`/ai/hybrid/purge-cloud/${encodeURIComponent(kbId)}`)
}

export { unwrap }
