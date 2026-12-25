/**
 * @description 页面路由配置
 */
import { createRouter, createWebHistory } from 'vue-router'
import { STORAGE_KEYS } from '../constants'

const routes = [
    { path: '/', redirect: '/login' },
    { path: '/index.html', redirect: '/login' },
    { path: '/login', component: () => import('../views/auth/LoginView.vue') },
    { path: '/register', component: () => import('../views/auth/RegisterView.vue') },
    { path: '/reset-password', component: () => import('../views/auth/ResetPasswordView.vue'), meta: { public: true } },
    { path: '/wecom-callback', component: () => import('../views/auth/WeComCallbackView.vue'), meta: { public: true } },
    { path: '/dashboard', component: () => import('../views/dashboard/WorkbenchView.vue') },
    { path: '/knowledge', component: () => import('../views/knowledge/KnowledgeBaseListView.vue') },
    { path: '/knowledge/:id', component: () => import('../views/knowledge/KnowledgeBaseDetailView.vue') },
    { path: '/spaces', component: () => import('../views/space/EnterpriseSpaceView.vue') },
    { path: '/governance', component: () => import('../views/governance/DocumentGovernanceView.vue') },
    { path: '/audit', component: () => import('../views/audit/AuditLogView.vue') },
    { path: '/hybrid-routing', component: () => import('../views/routing/HybridRoutingView.vue') },
    { path: '/wecom', component: () => import('../views/wecom/WeComIntegrationView.vue') },
    { path: '/chat-capture', component: () => import('../views/wecom/ChatCaptureView.vue') },
    { path: '/feedback', component: () => import('../views/feedback/QaFeedbackView.vue') },
    { path: '/open-api', component: () => import('../views/openapi/OpenApiView.vue') },
    { path: '/profile', component: () => import('../views/profile/ProfileView.vue') },
    { path: '/ai-settings', component: () => import('../views/profile/AIProviderSettingsView.vue') },
    { path: '/ppt-runtime', name: 'pptRuntime', component: () => import('../views/dashboard/PptRuntime.vue')},
    { path: '/aiops', component: () => import('../views/aiops/AIOpsView.vue') },
    { path: '/toolbox', component: () => import('../views/toolbox/DocumentToolbox.vue') },
    { path: '/quiz/:id?', name: 'smartQuiz', component: () => import('../views/quiz/QuizPracticeView.vue') },
    { path: '/editor/chat-mode', redirect: '/dashboard' },
    { path: '/editor/:id', component: () => import('../views/editor/EditorView.vue') },
    { path: '/agent-workbench', component: () => import('../views/agent/AgentWorkbench.vue') },
    { path: '/:pathMatch(.*)*', redirect: '/dashboard' }
]

const router = createRouter({
    history: createWebHistory(),
    routes
})

// 路由守卫
router.beforeEach((to, from, next) => {
    const token = localStorage.getItem(STORAGE_KEYS.ACCESS_TOKEN)
    if (!to.meta.public && to.path !== '/login' && to.path !== '/register' && !token) {
        next('/login')
    } else {
        next()
    }
})

const CHUNK_RELOAD_KEY = 'smartdoc_chunk_reload_at'
const CHUNK_ERROR_PATTERN = /Failed to fetch dynamically imported module|Importing a module script failed|error loading dynamically imported module|Loading chunk|ChunkLoadError/i

router.onError((error, to) => {
    const message = String(error?.message || error || '')
    if (!CHUNK_ERROR_PATTERN.test(message)) return
    const lastAttempt = Number(sessionStorage.getItem(CHUNK_RELOAD_KEY) || 0)
    const now = Date.now()
    if (now - lastAttempt > 10000) {
        sessionStorage.setItem(CHUNK_RELOAD_KEY, String(now))
        window.location.assign(to?.fullPath || window.location.href)
    }
})

export default router
