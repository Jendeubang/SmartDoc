<template>
  <div class="cb-wrap">
    <el-card class="cb-card">
      <h2>企业微信登录验证中…</h2>
      <p v-if="!error">{{ statusText }}</p>
      <el-alert v-else type="error" :title="error" :closable="false" />
      <div v-if="error" style="margin-top:16px;">
        <el-button type="primary" @click="router.replace('/login')">返回登录页</el-button>
      </div>
    </el-card>
  </div>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { wecomApi } from '../../api/wecom'
import { STORAGE_KEYS } from '../../constants'

const route = useRoute()
const router = useRouter()
const statusText = ref('正在核验企业微信身份并校验在职状态…')
const error = ref('')

onMounted(async () => {
  const code = String(route.query.code || '')
  const state = String(route.query.state || '')
  if (!code || !state) {
    error.value = '缺少企业微信回调参数 code 或 state'
    return
  }
  try {
    const res = await wecomApi.oauthCallback(code, state)
    const data = res.data || {}
    if (!data.accessToken) throw new Error('登录失败：未返回访问令牌')
    localStorage.setItem(STORAGE_KEYS.ACCESS_TOKEN, data.accessToken)
    // Refresh token is stored in an HttpOnly SameSite=Lax cookie by the backend.
    localStorage.removeItem(STORAGE_KEYS.REFRESH_TOKEN)
    if (data.user?.id) localStorage.setItem('userId', String(data.user.id))
    localStorage.setItem(STORAGE_KEYS.USER_INFO, JSON.stringify(data.user || {}))
    if (data.user?.username) localStorage.setItem('userName', data.user.username)
    router.replace(data.redirect || '/dashboard')
  } catch (e) {
    error.value = e?.message || '企业微信免登失败'
  }
})
</script>

<style scoped>
.cb-wrap { height: 100vh; display: flex; align-items: center; justify-content: center; background: #f4f6f2; }
.cb-card { width: min(440px, calc(100vw - 32px)); text-align: center; border-radius: 12px; }
</style>
