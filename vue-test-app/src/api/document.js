/**
 * @description 文档业务 API
 */
import request from '../utils/request'

export const docApi = {
    // 获取用户所有的文档列表
    getUserDocs: (userId, config = {}) => {
        return request.get(`/documents/user/${userId}`, config)
    },

    // 获取单个文档详情（含 content 和 summary）
    getDocDetail: (id) => {
        return request.get(`/documents/${id}`)
    },

    // 读取原始上传文件的正文（不触发重新解析或覆盖当前文档）
    getOriginalSourceContent: (id) => {
        return request.get(`/documents/${id}/source-content`)
    },

    // 新增全文搜索接口
    searchDocs: (keyword) => {
        return request.get('/documents/search', {
            params: { keyword }
        })
    },

    // 创建文档
    createDoc: (data) => {
        return request.post('/documents', data) // data 对应后端的 DocumentCreateDTO
    },

    // Item 6: 网页 URL 一键抓取入库 & 在线新建纯文本文档
    importUrl: (data) => request.post('/documents/import-url', data, { timeout: 30000 }),
    importText: (data) => request.post('/documents/import-text', data),
    // Item 7: 上传前 SHA-256 去重预检
    checkDuplicate: (data) => request.post('/documents/check-duplicate', data),

    // 更新文档内容 (保存编辑)
    reparseDoc: (id) => request.post(`/documents/${id}/reparse`),

    updateDoc: (id, data) => {
        return request.put(`/documents/${id}`, data)
    },

    // 获取文档所有历史版本
    getVersions: (id) => {
        return request.get(`/documents/${id}/versions`)
    },

    // 恢复到指定版本
    restoreVersion: (id, versionNumber) => {
        return request.post(`/documents/${id}/restore/${versionNumber}`)
    },

    getVersionDiff: (id, from, to) => request.get(`/documents/${id}/versions/diff`, { params: { from, to } }),

    getComments: (id) => request.get(`/documents/${id}/comments`),
    createComment: (id, data) => request.post(`/documents/${id}/comments`, data),
    deleteComment: (id, commentId) => request.delete(`/documents/${id}/comments/${commentId}`),

    getSuggestions: (id, status) => request.get(`/documents/${id}/suggestions`, { params: status ? { status } : {} }),
    createSuggestion: (id, data) => request.post(`/documents/${id}/suggestions`, data),
    decideSuggestion: (id, suggestionId, data) => request.post(`/documents/${id}/suggestions/${suggestionId}/decision`, data),

    // 删除文档
    deleteDoc: (id) => {
        return request.delete(`/documents/${id}`)
    },

    getTrash: () => request.get('/documents/trash'),

    restoreDeleted: (id) => request.post(`/documents/${id}/restore`),

    purgeDoc: (id) => request.delete(`/documents/${id}/purge`),

    getCategories: () => request.get('/documents/categories'),
    createCategory: (data) => request.post('/documents/categories', data),
    deleteCategory: (id) => request.delete(`/documents/categories/${id}`),
    deleteCategoryByName: (name) => request.delete('/documents/categories', { params: { name } }),

    grantCollaborator: (id, collaboratorUserId, role = 'editor', expiresHours = 0) => {
        return request.post(`/documents/${id}/collaborators/${collaboratorUserId}`, null, {
            params: { role, expiresHours }
        })
    },

    revokeCollaborator: (id, collaboratorUserId) => {
        return request.delete(`/documents/${id}/collaborators/${collaboratorUserId}`)
    },

    getCollaborators: (id) => {
        return request.get(`/documents/${id}/collaborators`)
    },

    getParagraphLocks: (id) => request.get('/documents/' + id + '/paragraph-locks'),
    acquireParagraphLock: (id, paragraphId) => request.post('/documents/' + id + '/paragraph-locks', { paragraphId }),
    releaseParagraphLock: (id, paragraphId) => request.delete('/documents/' + id + '/paragraph-locks/' + paragraphId),

    submitToolboxJob: (data) => request.post('/documents/toolbox/jobs', data),
    listToolboxJobs: (config = {}) => request.get('/documents/toolbox/jobs', config),
    retryToolboxJob: (jobId) => request.post(`/documents/toolbox/jobs/${jobId}/retry`),
    getToolboxJob: (jobId) => request.get(`/documents/toolbox/jobs/${jobId}`),
    downloadToolboxJob: (jobId) => request.get(`/documents/toolbox/jobs/${jobId}/download`, { responseType: 'blob' }),
    exportToolboxContent: (data) => request.post('/documents/toolbox/export', data, { responseType: 'blob', timeout: 120000 })
}
