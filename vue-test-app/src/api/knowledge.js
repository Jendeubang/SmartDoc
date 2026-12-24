import request from '../utils/request'

const unwrap = res => res?.data ?? res

export const kbApi = {
  list: () => request.get('/knowledge-bases'),
  get: id => request.get(`/knowledge-bases/${encodeURIComponent(id)}`),
  create: body => request.post('/knowledge-bases', body),
  update: (id, body) => request.put(`/knowledge-bases/${encodeURIComponent(id)}`, body),
  remove: id => request.delete(`/knowledge-bases/${encodeURIComponent(id)}`),
  documents: id => request.get(`/knowledge-bases/${encodeURIComponent(id)}/documents`),
  markReindexed: id => request.post(`/knowledge-bases/${encodeURIComponent(id)}/reindex-complete`)
}

export const kbChatApi = {
  conversations: () => request.get('/ai/kb-chat/conversations'),
  messages: id => request.get(`/ai/kb-chat/conversations/${encodeURIComponent(id)}/messages`),
  remove: id => request.delete(`/ai/kb-chat/conversations/${encodeURIComponent(id)}`),
  ask: body => request.post('/ai/kb-chat/ask', body)
}

export const governanceApi = {
  ledger: params => request.get('/governance/ledger', { params }),
  get: id => request.get(`/governance/documents/${encodeURIComponent(id)}`),
  update: (id, body) => request.put(`/governance/documents/${encodeURIComponent(id)}`, body),
  transition: (id, body) => request.post(`/governance/documents/${encodeURIComponent(id)}/transition`, body),
  users: () => request.get('/governance/users')
}

export const auditApi = {
  logs: params => request.get('/audit/logs', { params })
}

export const monitorApi = {
  summary: (days = 7) => request.get('/ai/monitor/summary', { params: { days } }),
  traces: (limit = 50) => request.get('/ai/monitor/traces', { params: { limit } }),
  trace: id => request.get(`/ai/monitor/traces/${encodeURIComponent(id)}`)
}

export const hybridApi = {
  getConfig: () => request.get('/ai/hybrid/config'),
  updateConfig: body => request.put('/ai/hybrid/config', body),
  testLocal: () => request.post('/ai/hybrid/test-local')
}

export { unwrap }
