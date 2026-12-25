import request from '../utils/request'

export const wecomApi = {
  status: () => request.get('/wecom/status'),
  oauthUrl: (mode = 'qr', redirect = '/dashboard') => request.get('/wecom/oauth/url', { params: { mode, redirect } }),
  oauthCallback: (code, state) => request.get('/wecom/oauth/callback', { params: { code, state } }),
  getConfig: () => request.get('/wecom/config'),
  updateConfig: body => request.put('/wecom/config', body),
  syncNow: () => request.post('/wecom/sync'),
  simulateSync: body => request.post('/wecom/sync/simulate', body),
  syncLogs: (limit = 20) => request.get('/wecom/sync/logs', { params: { limit } }),
  diagnostics: () => request.get('/wecom/diagnostics'),
  bindUser: (userId, wecomUserId) => request.post(`/wecom/users/${encodeURIComponent(userId)}/bind`, { wecomUserId }),
  aibotStatus: () => request.get('/ai/wecom/aibot/status'),
  aibotReconnect: () => request.post('/ai/wecom/aibot/reconnect'),
  aibotDisconnect: () => request.post('/ai/wecom/aibot/disconnect'),
  simulateBot: body => request.post('/ai/wecom/bot/simulate', body),
  simulateBotFile: (file, wecomUserId, knowledgeBaseId) => {
    const form = new FormData()
    form.append('file', file)
    form.append('wecomUserId', wecomUserId)
    if (knowledgeBaseId) form.append('knowledgeBaseId', knowledgeBaseId)
    return request.post('/ai/wecom/bot/simulate-file', form, { timeout: 120000 })
  }
}

export const feedbackApi = {
  submit: body => request.post('/ai/feedback', body),
  summary: (days = 30) => request.get('/ai/feedback/summary', { params: { days } }),
  list: params => request.get('/ai/feedback', { params }),
  update: (id, body) => request.put(`/ai/feedback/${encodeURIComponent(id)}`, body),
  promoteFaq: (id, body) => request.post(`/ai/feedback/${encodeURIComponent(id)}/promote-faq`, body)
}

export const wecomNotifyApi = {
  scanExpiry: () => request.post('/ai/wecom/notify/scan-expiry'),
  opsPatrol: () => request.post('/ai/wecom/notify/ops-patrol'),
  logs: (limit = 50) => request.get('/ai/wecom/notify/logs', { params: { limit } }),
  testWebhook: body => request.post('/ai/wecom/webhook/test', body)
}

export const openApiKeyApi = {
  list: () => request.get('/ai/open-api/keys'),
  create: body => request.post('/ai/open-api/keys', body),
  revoke: id => request.post(`/ai/open-api/keys/${encodeURIComponent(id)}/revoke`),
  remove: id => request.delete(`/ai/open-api/keys/${encodeURIComponent(id)}`),
  spec: () => request.get('/open/v1/spec')
}

export const brandingApi = {
  get: () => request.get('/system/branding')
}

export const spaceApi = {
  previewInvite: code => request.get(`/spaces/invite/${encodeURIComponent(code)}`, { skipAuthRefresh: true }),
  list: () => request.get('/spaces'),
  create: body => request.post('/spaces', body),
  update: (id, body) => request.put(`/spaces/${encodeURIComponent(id)}`, body),
  regenerateInvite: (id, validityDays) => request.post(`/spaces/${encodeURIComponent(id)}/invite-code/regenerate`, { validityDays }),
  members: id => request.get(`/spaces/${encodeURIComponent(id)}/members`),
  upsertMember: (id, body) => request.post(`/spaces/${encodeURIComponent(id)}/members`, body),
  removeMember: (id, userId) => request.delete(`/spaces/${encodeURIComponent(id)}/members/${encodeURIComponent(userId)}`),
  knowledgeBases: id => request.get(`/spaces/${encodeURIComponent(id)}/knowledge-bases`),
  shareKb: (id, body) => request.post(`/spaces/${encodeURIComponent(id)}/knowledge-bases`, body),
  unshareKb: (id, kbId) => request.delete(`/spaces/${encodeURIComponent(id)}/knowledge-bases/${encodeURIComponent(kbId)}`),
  joinRequests: id => request.get(`/spaces/${encodeURIComponent(id)}/join-requests`),
  reviewJoinRequest: (id, requestId, body) => request.post(`/spaces/${encodeURIComponent(id)}/join-requests/${encodeURIComponent(requestId)}/review`, body)
}

export const faqApi = {
  list: (knowledgeBaseId, keyword = '') => request.get('/ai/faq', { params: { knowledgeBaseId, keyword } }),
  create: body => request.post('/ai/faq', body),
  update: (id, body) => request.put(`/ai/faq/${encodeURIComponent(id)}`, body),
  remove: id => request.delete(`/ai/faq/${encodeURIComponent(id)}`),
  batchImport: (knowledgeBaseId, items) => request.post('/ai/faq/import', { knowledgeBaseId, items })
}

export const graphApi = {
  get: knowledgeBaseId => request.get('/ai/graph', { params: { knowledgeBaseId } }),
  build: knowledgeBaseId => request.post('/ai/graph/build', { knowledgeBaseId }, { timeout: 60000 }),
  query: (knowledgeBaseId, query) => request.post('/ai/graph/query', { knowledgeBaseId, query })
}

export const presetApi = {
  list: () => request.get('/ai/presets'),
  create: body => request.post('/ai/presets', body),
  update: (id, body) => request.put(`/ai/presets/${encodeURIComponent(id)}`, body),
  remove: id => request.delete(`/ai/presets/${encodeURIComponent(id)}`)
}

export const chatCaptureApi = {
  listArchives: (params = {}) => request.get('/ai/chat-capture/archives', { params }),
  getArchive: id => request.get(`/ai/chat-capture/archives/${encodeURIComponent(id)}`),
  refreshArchives: (body = {}) => request.post('/ai/chat-capture/archives/refresh', body, { timeout: 120000 }),
  listCandidates: (params = {}) => request.get('/ai/chat-capture/candidates', { params }),
  triggerCapture: (body = {}) => request.post('/ai/chat-capture/candidates/trigger', body, { timeout: 120000 }),
  importTranscript: body => request.post('/ai/chat-capture/candidates/import', body, { timeout: 120000 }),
  approveCandidate: (id, targetKbId) => request.post(`/ai/chat-capture/candidates/${encodeURIComponent(id)}/approve`, { targetKbId }),
  ignoreCandidate: id => request.post(`/ai/chat-capture/candidates/${encodeURIComponent(id)}/ignore`),
  listPolicies: () => request.get('/ai/chat-capture/policies'),
  savePolicy: body => request.post('/ai/chat-capture/policies', body),
  deletePolicy: chatId => request.delete(`/ai/chat-capture/policies/${encodeURIComponent(chatId)}`),
  listAttachments: (params = {}) => request.get('/ai/chat-capture/attachments', { params }),
  uploadAttachment: formData => request.post('/ai/chat-capture/attachments/upload', formData, { timeout: 120000 })
}
