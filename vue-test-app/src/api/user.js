/**
 * @description 用户模块 API 接口
 */
import request from '../utils/request'

export const userApi = {
    // 获取注册策略（首次初始化为管理员 / 仅邀请链接注册）
    registerPolicy: () => request.get('/users/register-policy', { skipAuthRefresh: true }),
    // 登录接口
    login: (data) => request.post('/users/login', data),
    // 注册接口
    register: (data) => request.post('/users/register', data),
    refresh: (refreshToken) => request.post('/users/refresh', { refreshToken }, { skipAuthRefresh: true }),
    logout: (refreshToken) => request.post('/users/logout', { refreshToken }),
    forgotPassword: (account) => request.post('/users/password/forgot', { account }, { skipAuthRefresh: true }),
    resetPassword: (token, newPassword) => request.post('/users/password/reset', { token, newPassword }, { skipAuthRefresh: true }),

    // 获取用户信息
    getUserInfo: (id) => {
        return request.get(`/users/${id}`)
    },

    updateProfile: (data) => request.put('/users/profile', data),
    syncWeComProfile: () => request.post('/users/profile/sync-wecom'),

    getUserByUsername: (username) => {
        return request.get('/users/lookup', {
            params: { username }
        })
    },

    // Item 11: 管理员账号安全与在线会话控制
    listAdminAccounts: () => request.get('/users/admin/accounts'),
    updateAccountStatus: (id, status) => request.put(`/users/admin/accounts/${id}/status`, { status }),
    forceLogout: (id) => request.post(`/users/${id}/force-logout`)
}
