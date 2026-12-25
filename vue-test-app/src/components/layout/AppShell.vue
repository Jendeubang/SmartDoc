<template>
  <div class="app-shell" :class="{ 'app-shell--chat': chatLayout }">
    <SmartDocSidebar
      :active="active"
      :user-name="userName"
      :user-email="userEmail"
      :admin="admin"
      :allowed-pages="allowedPages"
      :collapsed="sidebarCollapsed"
      :conversations="conversations"
      :active-conversation-id="activeConversationId"
      @navigate="navigate"
      @new-chat="startNewChat"
      @toggle-collapse="toggleCollapse"
      @open-conversation="openConversation"
      @delete-conversation="deleteConversation"
      @user-command="userCommand"
    />
    <main class="app-main" :class="{ 'app-main--chat': chatLayout }">
      <div v-if="weakPwdBanner" class="weak-pwd-banner">
        <span>安全提醒：当前账号正在使用默认测试口令，建议前往个人中心更换为更强密码。</span>
        <div class="weak-pwd-actions">
          <el-button size="small" type="warning" plain @click="router.push('/profile')">前往安全设置</el-button>
          <el-button size="small" text @click="dismissWeakPwd">暂不提醒</el-button>
        </div>
      </div>
      <slot />
    </main>
  </div>
</template>

<script setup>
import { onMounted, onUnmounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import SmartDocSidebar from './SmartDocSidebar.vue'
import { userApi } from '../../api/user'
import { kbChatApi, pageAclApi } from '../../api/knowledge'
import { STORAGE_KEYS } from '../../constants'
import { isAdmin } from '../../utils/jwt'

defineProps({
  active: { type: String, default: '' },
  chatLayout: { type: Boolean, default: false }
})

const router = useRouter()
const route = useRoute()
const userName = ref('User')
const userEmail = ref('')
const admin = ref(isAdmin())
const allowedPages = ref(null)
const sidebarCollapsed = ref(localStorage.getItem('smartdoc_sidebar_collapsed') === '1')
const conversations = ref([])
const activeConversationId = ref(localStorage.getItem('smartdoc_active_conversation') || '')
const weakPwdBanner = ref(localStorage.getItem('smartdoc_weak_pwd_warn') === '1')

const dismissWeakPwd = () => {
  weakPwdBanner.value = false
  localStorage.removeItem('smartdoc_weak_pwd_warn')
}

const toggleCollapse = () => {
  sidebarCollapsed.value = !sidebarCollapsed.value
  localStorage.setItem('smartdoc_sidebar_collapsed', sidebarCollapsed.value ? '1' : '0')
}

const loadConversations = async () => {
  try {
    const res = await kbChatApi.conversations()
    conversations.value = (res.data || []).slice(0, 30)
  } catch (_) {
    conversations.value = []
  }
}

const syncActiveConvFromStorage = () => {
  activeConversationId.value = localStorage.getItem('smartdoc_active_conversation') || ''
}

const handleConversationsChanged = () => {
  syncActiveConvFromStorage()
  loadConversations()
}

const loadPageAcl = async () => {
  try {
    const res = await pageAclApi.my()
    if (Array.isArray(res?.data?.allowedPages)) {
      allowedPages.value = res.data.allowedPages
    }
  } catch (_) { /* keep fallback */ }
}

const loadCurrentUserProfile = async () => {
  try {
    const uid = localStorage.getItem('userId')
    if (uid) {
      const res = await userApi.getUserInfo(uid)
      const user = res.data || {}
      userName.value = user.nickname || user.username || 'User'
      userEmail.value = user.email || ''
    }
  } catch (_) { /* keep fallback */ }
}

const handleProfileUpdated = () => loadCurrentUserProfile()

onMounted(async () => {
  window.addEventListener('smartdoc-conversations-changed', handleConversationsChanged)
  window.addEventListener('smartdoc-active-conv-changed', syncActiveConvFromStorage)
  window.addEventListener('smartdoc-page-acl-updated', loadPageAcl)
  window.addEventListener('smartdoc-profile-updated', handleProfileUpdated)
  loadPageAcl()
  await loadCurrentUserProfile()
  loadConversations()
})

onUnmounted(() => {
  window.removeEventListener('smartdoc-conversations-changed', handleConversationsChanged)
  window.removeEventListener('smartdoc-active-conv-changed', syncActiveConvFromStorage)
  window.removeEventListener('smartdoc-page-acl-updated', loadPageAcl)
  window.removeEventListener('smartdoc-profile-updated', handleProfileUpdated)
})

const routes = {
  workbench: '/dashboard',
  knowledge: '/knowledge',
  spaces: '/spaces',
  governance: '/governance',
  chatCapture: '/chat-capture',
  toolbox: '/toolbox',
  monitor: '/aiops',
  audit: '/audit',
  routing: '/hybrid-routing',
  wecom: '/wecom',
  feedback: '/feedback',
  openapi: '/open-api'
}

const navigate = key => {
  if (key === 'workbench') {
    startNewChat()
    return
  }
  if (routes[key]) router.push(routes[key])
}

const startNewChat = () => {
  localStorage.removeItem('smartdoc_active_conversation')
  activeConversationId.value = ''
  window.dispatchEvent(new CustomEvent('smartdoc-reset-workbench'))
  if (route.path !== '/dashboard') {
    router.push('/dashboard')
  }
}

const openConversation = conv => {
  if (!conv?.id) return
  localStorage.setItem('smartdoc_active_conversation', conv.id)
  activeConversationId.value = conv.id
  if (route.path === '/dashboard') {
    window.dispatchEvent(new CustomEvent('smartdoc-open-conversation', { detail: conv }))
  } else {
    router.push('/dashboard')
  }
}

const deleteConversation = async conv => {
  if (!conv?.id) return
  try {
    await kbChatApi.remove(conv.id)
    conversations.value = conversations.value.filter(c => c.id !== conv.id)
    if (activeConversationId.value === conv.id) {
      localStorage.removeItem('smartdoc_active_conversation')
      activeConversationId.value = ''
      window.dispatchEvent(new CustomEvent('smartdoc-reset-workbench'))
    }
    ElMessage.success('已删除对话')
  } catch (_) { /* handled by interceptor */ }
}

const userCommand = async command => {
  if (command === 'profile') {
    router.push('/profile')
    return
  }
  if (command === 'logout') {
    localStorage.removeItem(STORAGE_KEYS.ACCESS_TOKEN)
    localStorage.removeItem(STORAGE_KEYS.REFRESH_TOKEN)
    localStorage.removeItem(STORAGE_KEYS.USER_INFO)
    localStorage.removeItem('smartdoc_weak_pwd_warn')
    router.push('/login')
  }
}
</script>

<style scoped>
.app-shell {
  display: flex;
  width: 100%;
  height: 100vh;
  overflow: hidden;
  background: var(--smartdoc-page, #f6fafc);
  color: var(--smartdoc-text, #102a43);
}
.app-main {
  flex: 1;
  min-width: 0;
  height: 100vh;
  overflow-y: auto;
  background: var(--smartdoc-page, #f6fafc);
}
.app-main--chat {
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.weak-pwd-banner {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 9px 20px;
  background: #fdf6e7;
  border-bottom: 1px solid #ead8ad;
  color: #7d5b1e;
  font-size: 12.5px;
}
.weak-pwd-actions { display: flex; align-items: center; gap: 6px; }
</style>
