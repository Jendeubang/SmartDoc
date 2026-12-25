<template>
  <AppShell active="wecom">
    <div class="wecom-page">
      <header class="page-heading">
        <div>
          <h1><el-icon><ChatDotSquare /></el-icon>企业微信集成</h1>
        </div>
        <div class="heading-actions">
          <el-button :loading="diagLoading" plain @click="runDiagnostics">连通性自检</el-button>
          <el-button :loading="syncing" type="primary" plain @click="syncNow"><el-icon><Refresh /></el-icon>立即同步通讯录</el-button>
          <el-button @click="loadAll">刷新</el-button>
        </div>
      </header>

      <!-- 企微控制台连通性一键自检面板 -->
      <section v-if="diagnostics" class="diag-strip">
        <div class="diag-header">
          <div style="display:flex;align-items:center;gap:10px;">
            <strong>企微集成连通性自检面板</strong>
            <el-tag size="small" :type="diagnostics.overall === 'healthy' ? 'success' : diagnostics.overall === 'error' ? 'danger' : 'warning'">
              {{ diagnostics.overall === 'healthy' ? '全链路健康' : diagnostics.overall === 'error' ? '存在阻断错误' : '部分能力待配置' }}
            </el-tag>
            <span class="hint">检测耗时 {{ diagnostics.latencyMs ?? 0 }} ms</span>
          </div>
          <el-button size="small" text :loading="diagLoading" @click="runDiagnostics">重新检测</el-button>
        </div>
        <div class="diag-grid">
          <div v-for="item in (diagnostics.checks || [])" :key="item.key" class="diag-card" :class="item.status">
            <div class="diag-card-top">
              <strong>{{ item.label }}</strong>
              <el-tag size="small" :type="item.status === 'ok' ? 'success' : item.status === 'error' ? 'danger' : 'warning'">
                {{ item.status === 'ok' ? '正常' : item.status === 'error' ? '异常' : '提示' }}
              </el-tag>
            </div>
          </div>
        </div>
      </section>

      <!-- 精简双卡配置总览：已配置项默认收起，点「修改配置」弹窗编辑 -->
      <div class="summary-grid">
        <section class="panel summary-card">
          <div class="summary-head">
            <div class="summary-title">
              <h2>智能机器人长连接</h2>
              <el-tag size="small" :type="aibotStatusTagType">{{ aibotStatusLabel }}</el-tag>
            </div>
            <el-button size="small" plain @click="aibotDialog = true">
              <el-icon><Setting /></el-icon>{{ form.aibotId ? '修改配置' : '立即配置' }}
            </el-button>
          </div>
          <div class="kv-list">
            <div class="kv-item">
              <span>Bot ID</span>
              <strong>{{ form.aibotId || '未配置' }}</strong>
            </div>
            <div class="kv-item">
              <span>建连时间</span>
              <strong>{{ aibotStatus?.connectedAt || '—' }}</strong>
            </div>
            <div class="kv-item">
              <span>最近心跳</span>
              <strong>{{ aibotStatus?.lastHeartbeatAt || '—' }}</strong>
            </div>
            <div class="kv-item">
              <span>累计收到消息</span>
              <strong>{{ aibotStatus?.receivedCount ?? 0 }} 条</strong>
            </div>
          </div>
          <div v-if="aibotStatus?.lastError" class="aibot-err-bar">{{ aibotStatus.lastError }}</div>
          <div class="summary-footer">
            <span class="hint">{{ aibotStatus?.lastMessageAt ? `最近消息：${aibotStatus.lastMessageAt}` : '长连接自动保活与断线重连' }}</span>
            <div class="footer-btns">
              <el-button size="small" plain :loading="aibotLoading" @click="refreshAiBotStatus">刷新状态</el-button>
              <el-button
                v-if="aibotStatus?.connected || aibotStatus?.state === 'CONNECTING' || aibotStatus?.state === 'AUTHENTICATING'"
                size="small"
                plain
                type="danger"
                :loading="aibotLoading"
                @click="disconnectAiBot"
              >断开</el-button>
              <el-button
                v-else-if="form.aibotId"
                size="small"
                type="primary"
                plain
                :loading="aibotConnecting"
                @click="reconnectAiBotDirect"
              >建立连接</el-button>
            </div>
          </div>
        </section>

        <section class="panel summary-card">
          <div class="summary-head">
            <div class="summary-title">
              <h2>企微应用与通讯录配置</h2>
              <el-tag size="small" :type="form.enabled && form.corpId ? 'success' : 'info'">
                {{ form.enabled && form.corpId ? '已配置启用' : '待配置' }}
              </el-tag>
            </div>
            <el-button size="small" plain @click="appConfigDialog = true">
              <el-icon><Setting /></el-icon>{{ form.corpId ? '修改配置' : '立即配置' }}
            </el-button>
          </div>
          <div class="kv-list">
            <div class="kv-item">
              <span>企业 ID (CorpID)</span>
              <strong>{{ form.corpId || '未配置' }}</strong>
            </div>
            <div class="kv-item">
              <span>自建应用 AgentID</span>
              <strong>{{ form.agentId || '未配置' }}</strong>
            </div>
            <div class="kv-item">
              <span>默认知识库</span>
              <strong>{{ defaultKbName }}</strong>
            </div>
            <div class="kv-item">
              <span>定时同步通讯录</span>
              <strong>{{ form.syncCronEnabled ? '每 30 分钟自动同步' : '手动触发同步' }}</strong>
            </div>
          </div>
          <div class="summary-footer">
            <span class="hint">已同步 {{ departments.length }} 个部门 · {{ boundUserCount }} 位成员已绑定企微</span>
            <div class="footer-btns">
              <el-button size="small" type="primary" plain :loading="syncing" @click="syncNow">立即同步通讯录</el-button>
            </div>
          </div>
        </section>
      </div>

      <section class="panel" style="margin-top:16px;">
        <div class="panel-heading">
          <div><h2>组织部门树与成员企微绑定</h2></div>
          <el-button size="small" @click="deptDialog = true">新建部门</el-button>
        </div>
        <div class="two-col">
          <el-table :data="departmentTree" row-key="id" default-expand-all :tree-props="{ children: 'children' }" size="small" empty-text="暂无部门，可手动新建或同步企微通讯录">
            <el-table-column prop="name" label="部门名称（组织树）" min-width="160" />
            <el-table-column prop="memberCount" label="在职人数" width="85" />
            <el-table-column prop="wecomDeptId" label="企微部门ID" width="100" />
            <el-table-column label="操作" width="75"><template #default="{ row }"><el-button link type="danger" size="small" @click="deleteDept(row)">删除</el-button></template></el-table-column>
          </el-table>
          <el-table :data="users" size="small" empty-text="暂无成员">
            <el-table-column label="成员" min-width="110"><template #default="{ row }">{{ row.nickname || row.username }}</template></el-table-column>
            <el-table-column label="状态" width="70"><template #default="{ row }"><el-tag size="small" :type="row.status === 1 ? 'success' : 'danger'">{{ row.status === 1 ? '正常' : '停用' }}</el-tag></template></el-table-column>
            <el-table-column label="部门" min-width="130">
              <template #default="{ row }">
                <el-select :model-value="row.deptId" size="small" clearable placeholder="未分配" style="width:120px" @change="val => assignDept(row.id, val)">
                  <el-option v-for="d in departments" :key="d.id" :label="d.name" :value="d.id" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="企微 UserID" min-width="150">
              <template #default="{ row }">
                <el-input v-model="row._wecomDraft" size="small" placeholder="输入后回车绑定" @keyup.enter="bindWeCom(row)" @blur="bindWeCom(row)" />
              </template>
            </el-table-column>
          </el-table>
        </div>
      </section>

      <section class="panel" style="margin-top:16px;">
        <div class="panel-heading"><div><h2>通讯录同步历史</h2></div></div>
        <el-table :data="logs" size="small" empty-text="暂无同步记录">
          <el-table-column label="时间" width="170"><template #default="{ row }">{{ row.createdAt ? new Date(row.createdAt).toLocaleString() : '—' }}</template></el-table-column>
          <el-table-column prop="syncType" label="方式" width="90" />
          <el-table-column prop="status" label="状态" width="80" />
          <el-table-column prop="deptCount" label="部门" width="70" />
          <el-table-column prop="userCount" label="成员" width="70" />
          <el-table-column prop="disabledUsers" label="离职停权" width="90" />
          <el-table-column prop="message" label="详情" min-width="260" show-overflow-tooltip />
        </el-table>
      </section>

      <section class="panel" style="margin-top:16px;">
        <div class="panel-heading">
          <div>
            <h2>企微主动推送与告警明细</h2>
          </div>
          <div style="display:flex;gap:8px;flex-wrap:wrap;">
            <el-button size="small" plain :loading="triggeringNotify" @click="triggerExpiryScan">立即执行到期扫描</el-button>
            <el-button size="small" plain :loading="triggeringNotify" @click="triggerOpsPatrol">执行运维异常巡检</el-button>
          </div>
        </div>
        <el-table :data="alertLogs" size="small" empty-text="暂无企微推送历史记录">
          <el-table-column label="时间" width="165"><template #default="{ row }">{{ row.createdAt ? new Date(row.createdAt).toLocaleString() : '—' }}</template></el-table-column>
          <el-table-column prop="alertType" label="类型" width="130" />
          <el-table-column label="级别" width="80">
            <template #default="{ row }">
              <el-tag size="small" :type="row.severity === 'critical' ? 'danger' : row.severity === 'warning' ? 'warning' : 'info'">{{ row.severity || 'info' }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="recipients" label="接收成员" width="150" show-overflow-tooltip />
          <el-table-column prop="title" label="推送标题" min-width="200" show-overflow-tooltip />
          <el-table-column label="投递状态" width="95">
            <template #default="{ row }">
              <el-tag size="small" :type="row.delivered ? 'success' : 'warning'">{{ row.delivered ? '已送达' : '待配置/降级' }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="errorMessage" label="说明" min-width="180" show-overflow-tooltip />
        </el-table>
      </section>
    </div>

    <!-- 弹窗 1：智能机器人长连接配置 -->
    <el-dialog v-model="aibotDialog" title="智能机器人长连接配置（免域名 / 免可信 IP）" width="540px">
      <el-form label-position="top">
        <div class="switch-row" style="margin-bottom:14px;">
          <div><strong>启用智能机器人长连接</strong><small>开启后自动连接企微长连接网关并保持心跳，无需域名与公网 IP。</small></div>
          <el-switch v-model="form.aibotEnabled" />
        </div>
        <el-form-item label="Bot ID">
          <el-input v-model="form.aibotId" placeholder="例如 aibczBMhDyQQf0RR42dA2j42P1GkDzBl_nm" clearable />
        </el-form-item>
        <el-form-item :label="form.aibotSecretConfigured ? 'Secret（已配置，留空保持不变）' : 'Secret'">
          <el-input v-model="form.aibotSecret" type="password" show-password :placeholder="form.aibotSecretMasked || '在企微创建页面点击「获取」后粘贴至此'" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="aibotDialog = false">取消</el-button>
        <el-button type="primary" :loading="aibotConnecting" @click="saveAndConnectAiBot">保存并建立长连接</el-button>
      </template>
    </el-dialog>

    <!-- 弹窗 2：企微应用与通讯录配置 -->
    <el-dialog v-model="appConfigDialog" title="企微应用与通讯录配置" width="620px">
      <el-form label-position="top">
        <div class="switch-row" style="margin-bottom:14px;">
          <div><strong>启用企业微信自建应用集成</strong><small>用于通讯录部门同步、成员扫码免登与离职自动停权。</small></div>
          <el-switch v-model="form.enabled" />
        </div>
        <div class="two-col">
          <el-form-item label="企业 ID (CorpID)"><el-input v-model="form.corpId" placeholder="例如 ww1234567890abcdef" /></el-form-item>
          <el-form-item label="自建应用 AgentID"><el-input v-model="form.agentId" placeholder="例如 1000002" /></el-form-item>
        </div>
        <div class="two-col">
          <el-form-item :label="form.corpSecretConfigured ? '应用 Secret（已配置，留空保持不变）' : '应用 Secret'">
            <el-input v-model="form.corpSecret" type="password" show-password :placeholder="form.corpSecretMasked || '填写企微应用 Secret'" />
          </el-form-item>
          <el-form-item label="机器人默认知识库">
            <el-select v-model="form.defaultKbId" filterable style="width:100%">
              <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
            </el-select>
          </el-form-item>
        </div>
        <div class="two-col">
          <el-form-item label="回调 Token（可选）"><el-input v-model="form.callbackToken" placeholder="留空保持不变" /></el-form-item>
          <el-form-item label="EncodingAESKey（43位，可选）"><el-input v-model="form.encodingAesKey" placeholder="留空保持不变" /></el-form-item>
        </div>
        <el-form-item label="OAuth 回调地址（oauthRedirectUri）">
          <el-input v-model="form.oauthRedirectUri" placeholder="例如 https://kb.example.com/wecom-callback" />
        </el-form-item>
        <div class="switch-row">
          <div><strong>通讯录同步自动创建本地账号</strong><small>新入职员工自动建号并绑定部门权限；离职/停用成员即时停权并吊销 JWT 会话。</small></div>
          <el-switch v-model="form.autoCreateUser" />
        </div>
        <div class="switch-row">
          <div><strong>开启每 30 分钟定时同步通讯录</strong><small>自动拉取部门树与在职状态变化。</small></div>
          <el-switch v-model="form.syncCronEnabled" />
        </div>
      </el-form>
      <template #footer>
        <el-button @click="appConfigDialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveConfig">保存配置</el-button>
      </template>
    </el-dialog>

    <!-- 弹窗 3：新建部门 -->
    <el-dialog v-model="deptDialog" title="新建部门" width="420px">
      <el-form label-position="top">
        <el-form-item label="部门名称" required><el-input v-model="newDeptName" placeholder="例如 研发部 / 财务部" /></el-form-item>
        <el-form-item label="上级部门（可选，构成组织树）">
          <el-select v-model="newDeptParentId" clearable placeholder="设为顶级部门" style="width:100%">
            <el-option v-for="d in departments" :key="d.id" :label="d.name" :value="d.id" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer><el-button @click="deptDialog = false">取消</el-button><el-button type="primary" @click="createDept">创建</el-button></template>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { wecomApi, wecomNotifyApi } from '../../api/wecom'
import { deptApi, kbApi } from '../../api/knowledge'

const form = ref({
  enabled: false, corpId: '', agentId: '', corpSecret: '', corpSecretConfigured: false, corpSecretMasked: '',
  callbackToken: '', encodingAesKey: '', apiBaseUrl: 'https://qyapi.weixin.qq.com', defaultKbId: 'default',
  oauthRedirectUri: `${window.location.origin}/wecom-callback`,
  aibotEnabled: false, aibotId: '', aibotSecret: '', aibotSecretConfigured: false, aibotSecretMasked: '',
  autoCreateUser: true, autoSyncSpace: true, syncCronEnabled: false
})

const aibotDialog = ref(false)
const appConfigDialog = ref(false)
const aibotStatus = ref(null)
const aibotLoading = ref(false)
const aibotConnecting = ref(false)
const kbs = ref([])
const departments = ref([])
const users = ref([])
const logs = ref([])
const alertLogs = ref([])
const diagnostics = ref(null)
const diagLoading = ref(false)
const triggeringNotify = ref(false)
const saving = ref(false)
const syncing = ref(false)
const deptDialog = ref(false)
const newDeptName = ref('')
const newDeptParentId = ref('')

const defaultKbName = computed(() => {
  const hit = kbs.value.find(k => k.id === form.value.defaultKbId)
  return hit ? hit.name : (form.value.defaultKbId || '默认知识库')
})

const boundUserCount = computed(() => users.value.filter(u => u.wecomUserId && u.status === 1).length)

const departmentTree = computed(() => {
  const map = new Map()
  const list = (departments.value || []).map(d => ({ ...d, children: [] }))
  for (const node of list) map.set(node.id, node)
  const roots = []
  for (const node of list) {
    if (node.parentId && map.has(node.parentId) && node.parentId !== node.id) {
      map.get(node.parentId).children.push(node)
    } else {
      roots.push(node)
    }
  }
  return roots
})

const aibotStatusTagType = computed(() => {
  const st = aibotStatus.value?.state
  if (st === 'CONNECTED') return 'success'
  if (st === 'CONNECTING' || st === 'AUTHENTICATING') return 'warning'
  if (st === 'AUTH_FAILED' || st === 'ERROR') return 'danger'
  return 'info'
})

const aibotStatusLabel = computed(() => {
  const st = aibotStatus.value?.state
  if (st === 'CONNECTED') return '长连接在线'
  if (st === 'CONNECTING') return '连接中…'
  if (st === 'AUTHENTICATING') return '校验中…'
  if (st === 'AUTH_FAILED') return '认证失败'
  if (st === 'ERROR') return '连接异常'
  if (st === 'DISABLED') return '未启用'
  return '未连接'
})

const loadAll = async () => {
  const [cfgRes, kbRes, deptRes, userRes, logRes, alertRes, aibotRes] = await Promise.all([
    wecomApi.getConfig(),
    kbApi.list().catch(() => ({ data: [] })),
    deptApi.list().catch(() => ({ data: [] })),
    deptApi.users().catch(() => ({ data: [] })),
    wecomApi.syncLogs(20).catch(() => ({ data: [] })),
    wecomNotifyApi.logs(30).catch(() => ({ data: [] })),
    wecomApi.aibotStatus().catch(() => ({ data: null }))
  ])
  const c = cfgRes.data || {}
  form.value = {
    enabled: Boolean(c.enabled),
    corpId: c.corpId || '',
    agentId: c.agentId || '',
    corpSecret: '',
    corpSecretConfigured: Boolean(c.corpSecretConfigured),
    corpSecretMasked: c.corpSecretMasked || '',
    callbackToken: '',
    encodingAesKey: '',
    apiBaseUrl: c.apiBaseUrl || 'https://qyapi.weixin.qq.com',
    defaultKbId: c.defaultKbId || 'default',
    oauthRedirectUri: c.oauthRedirectUri || `${window.location.origin}/wecom-callback`,
    aibotEnabled: Boolean(c.aibotEnabled),
    aibotId: c.aibotId || '',
    aibotSecret: '',
    aibotSecretConfigured: Boolean(c.aibotSecretConfigured),
    aibotSecretMasked: c.aibotSecretMasked || '',
    autoCreateUser: c.autoCreateUser !== false,
    autoSyncSpace: c.autoSyncSpace !== false,
    syncCronEnabled: Boolean(c.syncCronEnabled)
  }
  aibotStatus.value = aibotRes.data || null
  kbs.value = kbRes.data || []
  departments.value = deptRes.data || []
  users.value = (userRes.data || []).map(u => ({ ...u, _wecomDraft: u.wecomUserId || '' }))
  logs.value = logRes.data || []
  alertLogs.value = alertRes.data || []
}

const refreshAiBotStatus = async () => {
  aibotLoading.value = true
  try {
    const res = await wecomApi.aibotStatus()
    aibotStatus.value = res.data || null
  } finally { aibotLoading.value = false }
}

const saveAndConnectAiBot = async () => {
  if (form.value.aibotEnabled) {
    if (!form.value.aibotId.trim()) {
      ElMessage.warning('请先填写智能机器人的 Bot ID')
      return
    }
    if (!form.value.aibotSecret.trim() && !form.value.aibotSecretConfigured) {
      ElMessage.warning('请先填写智能机器人的 Secret')
      return
    }
  }
  aibotConnecting.value = true
  try {
    await wecomApi.updateConfig(form.value)
    await wecomApi.aibotReconnect()
    await new Promise(resolve => setTimeout(resolve, 1600))
    await Promise.all([loadAll(), runDiagnostics().catch(() => {})])
    aibotDialog.value = false
    const st = aibotStatus.value?.state
    if (!form.value.aibotEnabled) {
      ElMessage.success('已关闭智能机器人长连接')
    } else if (st === 'CONNECTED') {
      ElMessage.success('企微智能机器人长连接已上线！')
    } else if (st === 'AUTH_FAILED') {
      ElMessage.error(aibotStatus.value?.lastError || 'Bot ID 或 Secret 校验失败，请重新核对')
    } else {
      ElMessage.info('配置已保存，正在建立长连接')
    }
  } finally { aibotConnecting.value = false }
}

const reconnectAiBotDirect = async () => {
  form.value.aibotEnabled = true
  await saveAndConnectAiBot()
}

const disconnectAiBot = async () => {
  aibotLoading.value = true
  try {
    const res = await wecomApi.aibotDisconnect()
    aibotStatus.value = res.data || null
    ElMessage.success('已断开智能机器人长连接')
  } finally { aibotLoading.value = false }
}

const runDiagnostics = async () => {
  diagLoading.value = true
  try {
    const res = await wecomApi.diagnostics()
    diagnostics.value = res.data || null
  } finally { diagLoading.value = false }
}

const triggerExpiryScan = async () => {
  triggeringNotify.value = true
  try {
    const res = await wecomNotifyApi.scanExpiry()
    ElMessage.success(res.data?.message || '已完成文档临期扫描')
    const r = await wecomNotifyApi.logs(30).catch(() => ({ data: [] }))
    alertLogs.value = r.data || []
  } finally { triggeringNotify.value = false }
}

const triggerOpsPatrol = async () => {
  triggeringNotify.value = true
  try {
    const res = await wecomNotifyApi.opsPatrol()
    ElMessage.success(res.data?.message || '已完成运维异常巡检')
    const r = await wecomNotifyApi.logs(30).catch(() => ({ data: [] }))
    alertLogs.value = r.data || []
  } finally { triggeringNotify.value = false }
}

onMounted(async () => {
  await loadAll()
  runDiagnostics().catch(() => {})
})

const saveConfig = async () => {
  saving.value = true
  try {
    await wecomApi.updateConfig(form.value)
    await wecomApi.aibotReconnect().catch(() => {})
    ElMessage.success('企业微信配置已保存')
    appConfigDialog.value = false
    await Promise.all([loadAll(), runDiagnostics().catch(() => {})])
  } finally { saving.value = false }
}

const syncNow = async () => {
  syncing.value = true
  try {
    const res = await wecomApi.syncNow()
    ElMessage.success(res.data?.message || '通讯录同步完成')
    await loadAll()
  } finally { syncing.value = false }
}

const createDept = async () => {
  if (!newDeptName.value.trim()) return ElMessage.warning('请输入部门名称')
  await deptApi.create({ name: newDeptName.value.trim(), parentId: newDeptParentId.value || null })
  newDeptName.value = ''
  newDeptParentId.value = ''
  deptDialog.value = false
  ElMessage.success('部门已创建')
  await loadAll()
}

const deleteDept = async row => {
  await deptApi.remove(row.id)
  ElMessage.success('部门已删除')
  await loadAll()
}

const assignDept = async (userId, deptId) => {
  await deptApi.assignUser(userId, deptId || '')
  ElMessage.success('部门归属已更新')
  await loadAll()
}

const bindWeCom = async row => {
  if ((row._wecomDraft || '').trim() === (row.wecomUserId || '').trim()) return
  await wecomApi.bindUser(row.id, (row._wecomDraft || '').trim())
  row.wecomUserId = (row._wecomDraft || '').trim()
  ElMessage.success('企微 UserID 绑定已更新')
}
</script>

<style scoped>
.wecom-page { max-width: 1460px; margin: 0 auto; padding: 28px 36px 50px; color: var(--smartdoc-text, #102a43); }
.page-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 18px; }
.page-heading h1 { display: flex; align-items: center; gap: 10px; margin: 0; font-size: 24px; color: #102a43; }
.page-heading p { margin: 6px 0 0; color: #526a7e; font-size: 13px; }
.heading-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.panel { padding: 18px 20px; border: 1px solid #d5e8f2; border-radius: 14px; background: rgba(255, 255, 255, .86); }
.panel-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; margin-bottom: 14px; }
.panel-heading h2 { margin: 0; color: #1d3b55; font-size: 15.5px; }
.panel-heading p { margin: 4px 0 0; color: #8299ab; font-size: 12px; }
.two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.summary-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; }
.summary-card { display: flex; flex-direction: column; gap: 12px; }
.summary-head { display: flex; justify-content: space-between; align-items: center; gap: 10px; }
.summary-title { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.summary-title h2 { margin: 0; font-size: 15.5px; color: #102a43; }
.summary-desc { margin: 0; font-size: 12.5px; color: #526a7e; line-height: 1.5; }
.kv-list { display: grid; grid-template-columns: 1fr 1fr; gap: 8px 14px; padding: 12px 14px; border-radius: 10px; background: #f6fafc; border: 1px solid #e1f2fa; }
.kv-item { display: flex; flex-direction: column; gap: 2px; min-width: 0; }
.kv-item span { font-size: 11px; color: #526a7e; }
.kv-item strong { font-size: 13px; color: #102a43; font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.aibot-err-bar { padding: 8px 12px; border-radius: 8px; background: #fdf0ef; border: 1px solid #f2ccc8; color: #b8423a; font-size: 12px; }
.summary-footer { margin-top: auto; padding-top: 10px; border-top: 1px dashed #e1f2fa; display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; }
.footer-btns { display: flex; gap: 8px; align-items: center; }
.switch-row { display: flex; justify-content: space-between; align-items: center; gap: 16px; padding: 10px 12px; margin-bottom: 10px; border-radius: 10px; background: #e9f5fc; }
.switch-row strong, .switch-row small { display: block; }
.switch-row strong { font-size: 13px; color: #3a546c; }
.switch-row small { font-size: 11px; color: #8299ab; margin-top: 3px; }
.hint { font-size: 12px; color: #526a7e; }
.diag-strip { margin-bottom: 16px; padding: 14px 18px; border-radius: 14px; border: 1px solid #cce6f4; background: rgba(246, 250, 244, 0.9); }
.diag-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px; flex-wrap: wrap; gap: 8px; color: #1d3b55; font-size: 13.5px; }
.diag-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 10px; }
.diag-card { padding: 11px 14px; border-radius: 10px; background: #ffffff; border: 1px solid #e1f2fa; }
.diag-card.ok { border-left: 3px solid #529b5b; }
.diag-card.warn { border-left: 3px solid #d19b3e; }
.diag-card.error { border-left: 3px solid #cf564c; }
.diag-card-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; font-size: 13px; color: #1d3b55; }
@media (max-width: 980px) { .summary-grid, .two-col { grid-template-columns: 1fr; } .wecom-page { padding: 20px 16px; } }
</style>
