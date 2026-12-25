<template>
  <div class="auth-bg">
    <el-card class="auth-card" shadow="hover">
      <div class="logo">
        <img :src="branding.logoUrl || '/smartdoc-icon.png'" :alt="branding.brandName" style="height:30px;width:30px;vertical-align:middle;margin-right:8px;border-radius:8px;object-fit:contain;background:#fff;border:1px solid #e3eef4;padding:2px;" />
        {{ branding.brandName }}
      </div>
      <h2 class="title">{{ policy.firstUserBecomesAdmin ? '初始化企业知识库管理员' : '受邀注册企业账号' }}</h2>

      <el-alert
        v-if="policy.firstUserBecomesAdmin"
        type="success"
        :closable="false"
        show-icon
        class="policy-alert"
        title="首次初始化：首位注册用户将自动成为系统管理员"
        description="注册完成后会自动创建企业主空间并生成成员邀请链接，后续成员仅能通过邀请链接注册。"
      />

      <el-alert
        v-else-if="inviteInfo"
        type="info"
        :closable="false"
        show-icon
        class="policy-alert"
        :title="`受邀加入：${inviteInfo.spaceName}`"
        :description="`默认角色：${inviteInfo.defaultMemberRole === 'editor' ? '编辑成员 (editor)' : '只读成员 (viewer)'} · ${inviteInfo.requireApproval ? '需管理员审批激活' : '注册后立即生效'}`"
      />

      <el-alert
        v-else-if="policy.inviteOnly"
        type="warning"
        :closable="false"
        show-icon
        class="policy-alert"
        title="已关闭公开注册"
        description="请通过企业管理员分享的邀请链接打开本页面，或在下方输入有效邀请码。"
      />

      <el-alert
        v-if="inviteError"
        type="error"
        :closable="false"
        show-icon
        class="policy-alert"
        :title="inviteError"
      />

      <el-form :model="form" :rules="rules" ref="formRef" label-position="top">
        <el-form-item v-if="policy.firstUserBecomesAdmin" label="企业主空间名称（选填）">
          <el-input v-model="form.spaceName" placeholder="例如：星云科技企业知识库" size="large" />
        </el-form-item>

        <el-form-item v-if="policy.inviteOnly" label="企业邀请码" prop="inviteCode">
          <el-input
            v-model="form.inviteCode"
            placeholder="请输入管理员提供的邀请码"
            size="large"
            @blur="verifyInviteCode"
          >
            <template #append>
              <el-button :loading="verifyingInvite" @click="verifyInviteCode">验证</el-button>
            </template>
          </el-input>
        </el-form-item>

        <el-form-item label="用户名 / 昵称" prop="username">
          <el-input v-model="form.username" placeholder="请输入登录用户名" size="large" />
        </el-form-item>

        <el-form-item label="邮箱" prop="email">
          <el-input v-model="form.email" placeholder="例如: name@company.com" size="large" />
        </el-form-item>

        <el-form-item label="手机号" prop="phone">
          <el-input v-model="form.phone" placeholder="11位手机号" size="large" />
        </el-form-item>

        <el-form-item v-if="inviteInfo?.requireApproval" label="申请加入说明（选填）">
          <el-input
            v-model="form.joinMessage"
            placeholder="例如：研发部新入职员工，申请查阅内部文档"
            size="large"
          />
        </el-form-item>

        <el-form-item label="设置密码" prop="password">
          <el-input
            v-model="form.password"
            type="password"
            show-password
            placeholder="10位以上，含大小写字母、数字与特殊符号"
            size="large"
            @input="checkPasswordStrength"
          />

          <div class="password-checklist">
            <div :class="['check-item', strength.length ? 'met' : '']">
              <el-icon><CircleCheck v-if="strength.length" /><CircleClose v-else /></el-icon>
              至少 10 个字符
            </div>
            <div :class="['check-item', strength.upper ? 'met' : '']">
              <el-icon><CircleCheck v-if="strength.upper" /><CircleClose v-else /></el-icon>
              包含大写字母
            </div>
            <div :class="['check-item', strength.lower ? 'met' : '']">
              <el-icon><CircleCheck v-if="strength.lower" /><CircleClose v-else /></el-icon>
              包含小写字母
            </div>
            <div :class="['check-item', strength.mixed ? 'met' : '']">
              <el-icon><CircleCheck v-if="strength.mixed" /><CircleClose v-else /></el-icon>
              包含数字和特殊符号 (@$!%*?&#)
            </div>
          </div>
        </el-form-item>

        <el-button
          type="primary"
          class="submit-btn"
          size="large"
          @click="handleRegister"
          :loading="loading"
          :disabled="!canSubmit"
        >
          {{ submitButtonText }}
        </el-button>

        <div class="footer-text">
          <router-link to="/login">已有账号？返回登录</router-link>
        </div>
      </el-form>
    </el-card>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { REGEX } from '../../constants'
import { userApi } from '../../api/user'
import { spaceApi } from '../../api/wecom'
import { useBranding } from '../../utils/branding'

const branding = useBranding()
const route = useRoute()
const router = useRouter()
const formRef = ref(null)
const loading = ref(false)
const verifyingInvite = ref(false)

const policy = reactive({
  initialized: true,
  firstUserBecomesAdmin: false,
  inviteOnly: true
})

const inviteInfo = ref(null)
const inviteError = ref('')

const form = ref({
  username: '',
  email: '',
  phone: '',
  password: '',
  inviteCode: '',
  spaceName: '',
  joinMessage: ''
})

const strength = reactive({
  length: false,
  upper: false,
  lower: false,
  mixed: false
})

const checkPasswordStrength = () => {
  const pwd = form.value.password
  strength.length = pwd.length >= 10
  strength.upper = REGEX.HAS_UPPER.test(pwd)
  strength.lower = REGEX.HAS_LOWER.test(pwd)
  strength.mixed = REGEX.HAS_NUMBER.test(pwd) && REGEX.HAS_SPECIAL.test(pwd)
}

const isPasswordValid = computed(() => {
  return strength.length && strength.upper && strength.lower && strength.mixed
})

const canSubmit = computed(() => {
  if (!isPasswordValid.value) return false
  if (policy.inviteOnly && !form.value.inviteCode.trim()) return false
  return true
})

const submitButtonText = computed(() => {
  if (policy.firstUserBecomesAdmin) return '初始化管理员并进入系统'
  if (inviteInfo.value?.requireApproval) return '提交受邀注册申请'
  return '确认受邀并注册'
})

const rules = {
  username: [{ required: true, message: '用户名不能为空', trigger: 'blur' }],
  email: [{ required: true, message: '请输入有效邮箱', trigger: 'blur' }],
  phone: [{ required: true, message: '请输入11位手机号', trigger: 'blur' }],
  inviteCode: [{ required: true, message: '请输入邀请码或通过邀请链接访问', trigger: 'blur' }]
}

const verifyInviteCode = async () => {
  const code = form.value.inviteCode.trim()
  inviteError.value = ''
  if (!code) {
    inviteInfo.value = null
    return
  }
  verifyingInvite.value = true
  try {
    const res = await spaceApi.previewInvite(code)
    inviteInfo.value = res.data || null
  } catch (err) {
    inviteInfo.value = null
    inviteError.value = err?.message || '邀请链接无效或已过期，请联系管理员重新生成'
  } finally {
    verifyingInvite.value = false
  }
}

onMounted(async () => {
  const queryInvite = String(route.query.invite || '').trim()
  if (queryInvite) {
    form.value.inviteCode = queryInvite
  }
  try {
    const res = await userApi.registerPolicy()
    const data = res.data || {}
    policy.initialized = Boolean(data.initialized)
    policy.firstUserBecomesAdmin = Boolean(data.firstUserBecomesAdmin)
    policy.inviteOnly = Boolean(data.inviteOnly)
  } catch (_) {
    // Keep conservative invite-only default if policy lookup fails
  }
  if (queryInvite && policy.inviteOnly) {
    await verifyInviteCode()
  }
})

const handleRegister = () => {
  formRef.value.validate(async (valid) => {
    if (!valid) return
    loading.value = true
    try {
      const res = await userApi.register(form.value)
      const created = res.data || {}
      if (created.pendingApproval) {
        ElMessage.success(`注册申请已提交至【${created.joinedSpaceName || '企业空间'}】，请等待管理员审批通过后登录`)
      } else if (created.role === 'ADMIN') {
        ElMessage.success('系统初始化完成！您已成为首位管理员，请登录')
      } else if (created.joinedSpaceName) {
        ElMessage.success(`注册成功，已自动加入【${created.joinedSpaceName}】，请登录`)
      } else {
        ElMessage.success('注册成功，请登录！')
      }
      router.push('/login')
    } finally {
      loading.value = false
    }
  })
}
</script>

<style scoped>
.auth-bg {
  min-height: 100vh;
  padding: 24px 16px;
  display: flex;
  justify-content: center;
  align-items: center;
  background: #f4f7f9;
}
.auth-card { width: 460px; max-width: 100%; padding: 18px 26px; border-radius: 14px; }
.logo { text-align: center; font-size: 24px; font-weight: 700; color: var(--smartdoc-primary, #3a546c); margin-bottom: 6px; }
.title { text-align: center; font-size: 16px; color: #3a546c; margin: 0 0 18px; }
.policy-alert { margin-bottom: 16px; }

.password-checklist {
  margin-top: 10px;
  background: #f8f9fa;
  padding: 10px 12px;
  border-radius: 8px;
}
.check-item {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: #909399;
  margin-bottom: 4px;
  transition: all 0.25s;
}
.check-item.met { color: #67C23A; font-weight: 500; }
.check-item .el-icon { font-size: 14px; }

.submit-btn { width: 100%; margin-top: 14px; }
.footer-text { text-align: center; margin-top: 16px; font-size: 14px; }
</style>
