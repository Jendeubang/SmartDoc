<template>
  <AppShell active="spaces">
    <div class="org-page">
      <div class="page-head">
        <div>
          <h1 class="page-title">组织架构与成员</h1>
        </div>
        <div class="head-actions">
          <el-button type="primary" plain :loading="syncing" @click="syncWeComNow">
            <el-icon><Refresh /></el-icon>同步企微通讯录
          </el-button>
          <el-button @click="deptDialogVisible = true">新建部门</el-button>
          <el-button :loading="loading" @click="loadAll">刷新</el-button>
        </div>
      </div>

      <div class="org-layout">
        <!-- 左侧：企微部门目录树 -->
        <el-card class="dept-card" shadow="never">
          <template #header>
            <div class="card-header">
              <span>组织部门 ({{ departments.length }})</span>
            </div>
          </template>

          <button
            type="button"
            class="dept-item"
            :class="{ active: selectedDeptId === '' }"
            @click="selectedDeptId = ''"
          >
            <span class="dept-name"><el-icon><OfficeBuilding /></el-icon>全部成员</span>
            <span class="dept-count">{{ activeUserCount }}</span>
          </button>

          <div
            v-for="dept in flattenedDepts"
            :key="dept.id"
            class="dept-item"
            :class="{ active: selectedDeptId === dept.id }"
            :style="{ paddingLeft: `${12 + dept.depth * 18}px` }"
            @click="selectedDeptId = dept.id"
          >
            <span class="dept-name">
              <el-icon><Folder /></el-icon>
              <span>{{ dept.name }}</span>
              <el-tag v-if="dept.wecomDeptId" size="small" type="success" effect="plain">企微</el-tag>
            </span>
            <span class="dept-right">
              <span class="dept-count">{{ dept.memberCount || 0 }}</span>
              <el-button
                v-if="!dept.wecomDeptId"
                link
                type="danger"
                size="small"
                @click.stop="deleteDept(dept)"
              >删除</el-button>
            </span>
          </div>

          <div v-if="!departments.length && !loading" class="empty-tip">
            暂无部门，点击右上角「同步企微通讯录」或「新建部门」。
          </div>
        </el-card>

        <!-- 右侧：成员列表 + 邀请注册链接 -->
        <div class="org-main">
          <el-card shadow="never" class="main-card">
            <el-tabs v-model="activeTab">
              <el-tab-pane :label="`成员列表 (${filteredUsers.length})`" name="members">
                <div class="toolbar-row">
                  <el-input v-model="userKeyword" placeholder="搜索姓名、账号或企微 UserID" clearable style="width:260px" />
                  <span class="toolbar-hint">{{ currentDeptName }}</span>
                </div>
                <el-table :data="filteredUsers" size="small" empty-text="当前部门暂无成员">
                  <el-table-column label="成员" min-width="150">
                    <template #default="{ row }">
                      <strong>{{ row.nickname || row.username }}</strong>
                      <div class="sub-text">@{{ row.username }}</div>
                    </template>
                  </el-table-column>
                  <el-table-column label="所属部门" min-width="180">
                    <template #default="{ row }">
                      <el-select
                        :model-value="row.deptId"
                        size="small"
                        clearable
                        placeholder="未分配部门"
                        style="width:160px"
                        @change="val => assignDept(row.id, val)"
                      >
                        <el-option v-for="d in departments" :key="d.id" :label="d.name" :value="d.id" />
                      </el-select>
                    </template>
                  </el-table-column>
                  <el-table-column label="企微账号" min-width="160">
                    <template #default="{ row }">
                      <el-tag v-if="row.wecomUserId" size="small" type="success" effect="plain">{{ row.wecomUserId }}</el-tag>
                      <span v-else class="sub-text">未绑定</span>
                    </template>
                  </el-table-column>
                  <el-table-column label="系统角色" width="100">
                    <template #default="{ row }">
                      <el-tag size="small" :type="row.role === 'admin' ? 'danger' : 'info'">
                        {{ row.role === 'admin' ? '管理员' : '成员' }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column label="状态" width="90">
                    <template #default="{ row }">
                      <el-tag size="small" :type="row.status === 1 ? 'success' : 'danger'">
                        {{ row.status === 1 ? '在职' : '已停权' }}
                      </el-tag>
                    </template>
                  </el-table-column>
                </el-table>
              </el-tab-pane>

              <el-tab-pane :label="`邀请注册与审批${pendingRequests.length ? ` (${pendingRequests.length})` : ''}`" name="invite">
                <div v-if="primaryInvite" class="invite-panel">
                  <div class="invite-label">企业专属成员注册邀请链接</div>
                  <el-input :model-value="inviteUrl" readonly style="margin:10px 0 8px">
                    <template #append>
                      <el-button type="primary" @click="copyInviteLink">复制邀请链接</el-button>
                    </template>
                  </el-input>
                  <div class="invite-meta">
                    <span>邀请码：<code>{{ primaryInvite.inviteCode }}</code></span>
                    <span>有效期：{{ formatExpiry(primaryInvite.inviteCodeExpiresAt) }}</span>
                  </div>

                  <div class="policy-row">
                    <div class="policy-item">
                      <span>轮换有效期</span>
                      <el-select v-model="policyForm.inviteCodeValidityDays" size="small" style="width:120px">
                        <el-option :value="1" label="1 天有效" />
                        <el-option :value="7" label="7 天有效" />
                        <el-option :value="30" label="30 天有效" />
                        <el-option :value="0" label="永不过期" />
                      </el-select>
                      <el-button size="small" :loading="rotating" @click="regenerateInvite">重新生成链接</el-button>
                    </div>
                    <div class="policy-item">
                      <span>新成员需管理员审批</span>
                      <el-switch v-model="policyForm.requireApproval" />
                    </div>
                    <el-button type="primary" size="small" :loading="savingPolicy" @click="savePolicy">保存策略</el-button>
                  </div>

                  <div v-if="joinRequests.length" class="req-section">
                    <h3>待审批与历史入职申请</h3>
                    <el-table :data="joinRequests" size="small">
                      <el-table-column label="申请人" min-width="150">
                        <template #default="{ row }">{{ row.nickname || row.username }}</template>
                      </el-table-column>
                      <el-table-column prop="message" label="申请说明" min-width="180" />
                      <el-table-column label="状态" width="90">
                        <template #default="{ row }">
                          <el-tag size="small" :type="row.status === 'pending' ? 'warning' : row.status === 'approved' ? 'success' : 'danger'">
                            {{ row.status === 'pending' ? '待审批' : row.status === 'approved' ? '已通过' : '已拒绝' }}
                          </el-tag>
                        </template>
                      </el-table-column>
                      <el-table-column label="操作" width="150">
                        <template #default="{ row }">
                          <template v-if="row.status === 'pending'">
                            <el-button type="success" size="small" link @click="reviewRequest(row, 'approve')">通过</el-button>
                            <el-button type="danger" size="small" link @click="reviewRequest(row, 'reject')">拒绝</el-button>
                          </template>
                          <span v-else class="sub-text">已处理</span>
                        </template>
                      </el-table-column>
                    </el-table>
                  </div>
                </div>
                <div v-else class="empty-tip">暂无可用邀请配置</div>
              </el-tab-pane>
            </el-tabs>
          </el-card>
        </div>
      </div>

      <el-dialog v-model="deptDialogVisible" title="新建部门" width="420px">
        <el-form label-position="top">
          <el-form-item label="部门名称" required>
            <el-input v-model="newDept.name" placeholder="例如：研发部、财务部、人事行政部" />
          </el-form-item>
          <el-form-item label="上级部门（可选）">
            <el-select v-model="newDept.parentId" clearable placeholder="设为一级部门" style="width:100%">
              <el-option v-for="d in departments" :key="d.id" :label="d.name" :value="d.id" />
            </el-select>
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="deptDialogVisible = false">取消</el-button>
          <el-button type="primary" :loading="creatingDept" @click="createDept">创建</el-button>
        </template>
      </el-dialog>
    </div>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { deptApi } from '../../api/knowledge'
import { spaceApi, wecomApi } from '../../api/wecom'

const loading = ref(false)
const syncing = ref(false)
const activeTab = ref('members')
const departments = ref([])
const users = ref([])
const selectedDeptId = ref('')
const userKeyword = ref('')
const deptDialogVisible = ref(false)
const creatingDept = ref(false)
const newDept = ref({ name: '', parentId: '' })

const primaryInvite = ref(null)
const joinRequests = ref([])
const rotating = ref(false)
const savingPolicy = ref(false)
const policyForm = ref({ inviteCodeValidityDays: 30, defaultMemberRole: 'viewer', requireApproval: false })

const flattenedDepts = computed(() => {
  const byParent = new Map()
  for (const d of departments.value) {
    const p = d.parentId && departments.value.some(x => x.id === d.parentId) ? d.parentId : ''
    if (!byParent.has(p)) byParent.set(p, [])
    byParent.get(p).push(d)
  }
  const result = []
  const walk = (parentId, depth) => {
    for (const d of (byParent.get(parentId) || [])) {
      result.push({ ...d, depth })
      walk(d.id, depth + 1)
    }
  }
  walk('', 0)
  return result
})

const activeUserCount = computed(() => users.value.filter(u => u.status === 1).length)
const currentDeptName = computed(() => {
  if (!selectedDeptId.value) return '全部成员'
  const hit = departments.value.find(d => d.id === selectedDeptId.value)
  return hit ? hit.name : '当前部门'
})

const filteredUsers = computed(() => {
  const kw = userKeyword.value.trim().toLowerCase()
  return users.value.filter(u => {
    if (selectedDeptId.value && u.deptId !== selectedDeptId.value) return false
    if (!kw) return true
    return `${u.nickname || ''} ${u.username || ''} ${u.wecomUserId || ''} ${u.deptName || ''}`.toLowerCase().includes(kw)
  })
})

const pendingRequests = computed(() => joinRequests.value.filter(r => r.status === 'pending'))
const inviteUrl = computed(() => {
  if (!primaryInvite.value?.inviteCode) return ''
  return `${window.location.origin}/register?invite=${primaryInvite.value.inviteCode}`
})

const formatExpiry = val => {
  if (!val) return '永不过期'
  const d = new Date(val)
  return Number.isNaN(d.getTime()) ? String(val) : d.toLocaleString('zh-CN', { hour12: false })
}

const loadAll = async () => {
  loading.value = true
  try {
    const [dRes, uRes, spRes] = await Promise.all([
      deptApi.list().catch(() => ({ data: [] })),
      deptApi.users().catch(() => ({ data: [] })),
      spaceApi.list().catch(() => ({ data: [] }))
    ])
    departments.value = dRes.data || []
    users.value = uRes.data || []
    const list = spRes.data || []
    const primary = list.find(s => s.isPrimary) || list[0] || null
    primaryInvite.value = primary
    if (primary) {
      policyForm.value = {
        inviteCodeValidityDays: primary.inviteCodeValidityDays ?? 30,
        defaultMemberRole: primary.defaultMemberRole || 'viewer',
        requireApproval: Boolean(primary.requireApproval)
      }
      const reqRes = await spaceApi.joinRequests(primary.id).catch(() => ({ data: [] }))
      joinRequests.value = reqRes.data || []
    }
  } finally {
    loading.value = false
  }
}

const syncWeComNow = async () => {
  syncing.value = true
  try {
    const res = await wecomApi.syncNow()
    ElMessage.success(res.data?.message || '企微通讯录同步完成')
    await loadAll()
  } finally { syncing.value = false }
}

const assignDept = async (userId, deptId) => {
  await deptApi.assignUser(userId, deptId || '')
  ElMessage.success('成员部门已更新，权限立即生效')
  await loadAll()
}

const createDept = async () => {
  if (!newDept.value.name.trim()) { ElMessage.warning('请输入部门名称'); return }
  creatingDept.value = true
  try {
    await deptApi.create({ name: newDept.value.name.trim(), parentId: newDept.value.parentId || null })
    newDept.value = { name: '', parentId: '' }
    deptDialogVisible.value = false
    ElMessage.success('部门已创建')
    await loadAll()
  } finally { creatingDept.value = false }
}

const deleteDept = async dept => {
  try {
    await ElMessageBox.confirm(`删除部门“${dept.name}”？该部门下成员将变为未分配部门。`, '删除部门', { type: 'warning' })
    await deptApi.remove(dept.id)
    if (selectedDeptId.value === dept.id) selectedDeptId.value = ''
    ElMessage.success('部门已删除')
    await loadAll()
  } catch (_) { /* cancelled */ }
}

const copyInviteLink = async () => {
  if (!inviteUrl.value) return
  try {
    await navigator.clipboard.writeText(inviteUrl.value)
    ElMessage.success('邀请链接已复制')
  } catch (_) { ElMessage.info(inviteUrl.value) }
}

const regenerateInvite = async () => {
  if (!primaryInvite.value) return
  rotating.value = true
  try {
    await spaceApi.regenerateInvite(primaryInvite.value.id, { validityDays: policyForm.value.inviteCodeValidityDays })
    ElMessage.success('已重新生成邀请链接')
    await loadAll()
  } finally { rotating.value = false }
}

const savePolicy = async () => {
  if (!primaryInvite.value) return
  savingPolicy.value = true
  try {
    await spaceApi.update(primaryInvite.value.id, policyForm.value)
    ElMessage.success('邀请策略已保存')
    await loadAll()
  } finally { savingPolicy.value = false }
}

const reviewRequest = async (row, decision) => {
  if (!primaryInvite.value) return
  await spaceApi.reviewJoinRequest(primaryInvite.value.id, row.id, { decision })
  ElMessage.success(decision === 'approve' ? '已批准加入' : '已拒绝申请')
  await loadAll()
}

onMounted(loadAll)
</script>

<style scoped>
.org-page { max-width: 1460px; margin: 0 auto; padding: 30px 38px 48px; color: var(--smartdoc-text, #102a43); }
.page-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 20px; }
.page-title { margin: 0; font-size: 26px; color: #102a43; }
.page-subtitle { margin: 7px 0 0; color: #526a7e; font-size: 13px; }
.head-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.org-layout { display: grid; grid-template-columns: 290px minmax(0, 1fr); gap: 18px; align-items: start; }
.dept-card, .main-card { border-radius: 14px; border: 1px solid #e3eef4; background: rgba(255, 255, 255, .88); }
.card-header { display: flex; justify-content: space-between; align-items: center; font-weight: 700; color: #1d3b55; }
.dept-item {
  width: 100%; display: flex; align-items: center; justify-content: space-between; gap: 8px;
  padding: 10px 12px; margin-bottom: 4px; border: 0; border-radius: 9px; background: transparent;
  color: #1d3b55; font: inherit; font-size: 13.5px; cursor: pointer; text-align: left; box-sizing: border-box;
  transition: background .15s ease;
}
.dept-item:hover { background: #e9f5fc; }
.dept-item.active { background: #e1f2fa; color: #102a43; font-weight: 700; }
.dept-name { display: inline-flex; align-items: center; gap: 7px; min-width: 0; }
.dept-right { display: inline-flex; align-items: center; gap: 6px; flex: none; }
.dept-count { min-width: 22px; padding: 1px 7px; border-radius: 999px; background: rgba(14, 116, 184, .14); color: #3a546c; font-size: 11px; text-align: center; }
.toolbar-row { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; margin-bottom: 14px; }
.toolbar-hint { font-size: 12px; color: #526a7e; }
.sub-text { font-size: 11.5px; color: #8299ab; }
.invite-panel { padding: 4px 2px; }
.invite-label { font-size: 14px; font-weight: 700; color: #1d3b55; }
.invite-tip { margin: 6px 0 0; font-size: 12.5px; color: #526a7e; line-height: 1.6; }
.invite-meta { display: flex; gap: 18px; flex-wrap: wrap; font-size: 12px; color: #526a7e; margin-bottom: 16px; }
.policy-row { display: flex; align-items: center; gap: 18px; flex-wrap: wrap; padding: 12px 14px; border-radius: 10px; background: #e9f5fc; }
.policy-item { display: inline-flex; align-items: center; gap: 8px; font-size: 12.5px; color: #1d3b55; }
.req-section { margin-top: 20px; }
.req-section h3 { margin: 0 0 10px; font-size: 14px; color: #1d3b55; }
.empty-tip { padding: 28px 12px; text-align: center; font-size: 12.5px; color: #8299ab; }
@media (max-width: 900px) { .org-layout { grid-template-columns: 1fr; } .org-page { padding: 20px 16px; } }
</style>
