<template>
  <div class="app-shell" :class="{ 'app-shell--bare': bare }">
    <template v-if="!bare">
      <SmartDocSidebar :active="active" :user-name="userName" :admin="admin" @navigate="navigate" @user-command="userCommand" />
    </template>
    <template v-else>
      <button type="button" class="bare-menu" aria-label="打开导航" @click="drawer = true">
        <el-icon><Menu /></el-icon><span>SmartDoc</span>
      </button>
      <el-drawer v-model="drawer" direction="ltr" size="260px" :with-header="false" class="nav-drawer">
        <div class="drawer-nav">
          <SmartDocSidebar :active="active" :user-name="userName" :admin="admin" @navigate="navigate" @user-command="userCommand" />
        </div>
      </el-drawer>
    </template>
    <main class="app-main"><slot /></main>
  </div>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import SmartDocSidebar from './SmartDocSidebar.vue'
import { userApi } from '../../api/user'
import { STORAGE_KEYS } from '../../constants'
import { isAdmin } from '../../utils/jwt'

defineProps({
  active: { type: String, default: '' },
  bare: { type: Boolean, default: false }
})

const router = useRouter()
const userName = ref('User')
const admin = ref(isAdmin())
const drawer = ref(false)

onMounted(async () => {
  try {
    const uid = localStorage.getItem('userId')
    if (!uid) return
    const res = await userApi.getUserInfo(uid)
    const user = res.data || {}
    userName.value = user.nickname || user.username || 'User'
  } catch (_) { /* keep fallback */ }
})

const routes = {
  workbench: '/dashboard',
  knowledge: '/knowledge',
  governance: '/governance',
  toolbox: '/toolbox',
  monitor: '/aiops',
  audit: '/audit',
  routing: '/hybrid-routing'
}

const navigate = key => {
  drawer.value = false
  if (routes[key]) router.push(routes[key])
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
  background: var(--smartdoc-background, #f6f3ee);
  color: var(--smartdoc-text, #313b34);
}
.app-main {
  flex: 1;
  min-width: 0;
  height: 100vh;
  overflow-y: auto;
  background:
    radial-gradient(1200px 520px at 88% -12%, rgba(215, 224, 205, .65), transparent 60%),
    radial-gradient(820px 500px at 6% 110%, rgba(236, 219, 218, .48), transparent 64%),
    var(--smartdoc-background, #f6f3ee);
}
.bare-menu {
  position: fixed;
  left: 20px;
  top: 18px;
  z-index: 30;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 9px 13px;
  border: 1px solid var(--smartdoc-border, #d8ddcf);
  border-radius: 12px;
  background: rgba(255, 253, 249, .86);
  color: var(--smartdoc-primary-active, #4d6652);
  font: inherit;
  font-weight: 700;
  cursor: pointer;
  backdrop-filter: blur(10px);
}
.drawer-nav { height: calc(100vh - 40px); margin: -20px; }
.drawer-nav :deep(.smartdoc-sidebar) { width: 100% !important; min-width: 0; max-width: none; height: 100%; }
:deep(.nav-drawer .el-drawer__body) { padding: 20px; overflow: hidden; }
</style>
