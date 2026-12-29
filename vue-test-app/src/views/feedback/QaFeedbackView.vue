<template>
  <AppShell active="feedback">
    <div class="fb-page">
      <header class="page-heading">
        <div>
          <h1><el-icon><QuestionFilled /></el-icon>问答盲区与企微主动预警</h1>
        </div>
        <div class="heading-actions">
          <el-button :loading="scanningExpiry" @click="runExpiryScan">立即巡检临期文档</el-button>
          <el-button :loading="runningPatrol" @click="runOpsPatrol">执行运维巡检</el-button>
          <el-button @click="loadAll"><el-icon><Refresh /></el-icon>刷新</el-button>
        </div>
      </header>

      <section class="metric-grid">
        <article class="metric-card"><span>近 30 天反馈数</span><strong>{{ summary.total || 0 }}</strong><small>点赞 {{ summary.positiveCount || 0 }} · 点踩 {{ summary.negativeCount || 0 }}</small></article>
        <article class="metric-card"><span>问答满意度</span><strong>{{ summary.satisfactionRate ?? 100 }}<em>%</em></strong></article>
        <article class="metric-card"><span>待补齐盲区</span><strong class="warn">{{ summary.openBlindspots || 0 }}</strong></article>
        <article class="metric-card"><span>已沉淀标准 FAQ</span><strong class="ok">{{ summary.promotedFaqs || 0 }}</strong></article>
      </section>

      <el-tabs v-model="activeTab" class="fb-tabs">
        <el-tab-pane label="问答反馈与知识盲区台账" name="feedback">
          <section class="panel">
            <div class="filter-bar">
              <el-select v-model="filters.status" style="width:130px" @change="loadFeedbacks">
                <el-option label="全部状态" value="all" />
                <el-option label="待处理盲区" value="open" />
                <el-option label="已沉淀 FAQ" value="promoted" />
                <el-option label="已解决" value="resolved" />
                <el-option label="已忽略" value="ignored" />
              </el-select>
              <el-select v-model="filters.rating" style="width:120px" @change="loadFeedbacks">
                <el-option label="全部评价" value="all" />
                <el-option label="点踩/纠偏" value="down" />
                <el-option label="点赞" value="up" />
              </el-select>
            </div>
            <el-table :data="feedbacks" size="small" empty-text="暂无反馈记录，用户在工作台或企微点踩/纠偏后会出现在这里">
              <el-table-column label="时间" width="160"><template #default="{ row }">{{ formatTime(row.createdAt) }}</template></el-table-column>
              <el-table-column label="渠道" width="80"><template #default="{ row }"><el-tag size="small" :type="row.channel === 'wecom' ? 'success' : 'info'">{{ row.channel === 'wecom' ? '企微' : 'Web' }}</el-tag></template></el-table-column>
              <el-table-column label="来源" width="98"><template #default="{ row }"><el-tag size="small" :type="row.correction?.startsWith('[系统自动登记]') ? 'warning' : (row.rating === 'up' ? 'success' : 'danger')">{{ row.correction?.startsWith('[系统自动登记]') ? '自动盲区' : (row.rating === 'up' ? '点赞' : '点踩') }}</el-tag></template></el-table-column>
              <el-table-column prop="question" label="用户提问" min-width="200" show-overflow-tooltip />
              <el-table-column prop="correction" label="纠偏说明 / 正确口径" min-width="220" show-overflow-tooltip />
              <el-table-column label="知识库" width="150" show-overflow-tooltip><template #default="{ row }">{{ kbLabel(row) }}</template></el-table-column>
              <el-table-column label="状态" width="100"><template #default="{ row }"><el-tag size="small" :type="statusTag(row.status)">{{ statusLabel(row.status) }}</el-tag></template></el-table-column>
              <el-table-column label="操作" width="170" fixed="right">
                <template #default="{ row }">
                  <el-button v-if="row.status !== 'promoted'" text type="primary" size="small" @click="openPromote(row)">一键沉淀 FAQ</el-button>
                  <el-button v-if="row.status === 'open'" text size="small" @click="markIgnored(row)">忽略</el-button>
                </template>
              </el-table-column>
            </el-table>
          </section>
        </el-tab-pane>

        <el-tab-pane label="受控文档三级临期与运维告警日志" name="alerts">
          <section class="panel">
            <el-table :data="alertLogs" size="small" empty-text="暂无企微主动告警记录">
              <el-table-column label="时间" width="165"><template #default="{ row }">{{ formatTime(row.createdAt) }}</template></el-table-column>
              <el-table-column prop="alertType" label="告警类型" width="135" />
              <el-table-column label="级别" width="90"><template #default="{ row }"><el-tag size="small" :type="row.tier === 'expired' || row.tier === 'urgent' ? 'danger' : 'warning'">{{ row.tier }}</el-tag></template></el-table-column>
              <el-table-column prop="title" label="标题" min-width="200" show-overflow-tooltip />
              <el-table-column prop="recipients" label="接收人（企微）" width="160" show-overflow-tooltip />
              <el-table-column label="企微送达" width="90"><template #default="{ row }">{{ row.delivered ? '已推送' : '未启用/演练' }}</template></el-table-column>
              <el-table-column prop="content" label="告警详情" min-width="260" show-overflow-tooltip />
            </el-table>
          </section>
        </el-tab-pane>
      </el-tabs>
    </div>

    <el-dialog v-model="promoteVisible" title="一键沉淀为标准 Markdown FAQ" width="560px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="目标知识库" required>
          <el-select v-model="promoteForm.knowledgeBaseId" filterable style="width:100%">
            <el-option v-for="kb in kbs" :key="kb.id" :label="`${kb.name} (${kb.sensitivityLevel})`" :value="kb.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="FAQ 文档标题" required><el-input v-model="promoteForm.title" maxlength="100" /></el-form-item>
        <el-form-item label="标准问题" required><el-input v-model="promoteForm.question" type="textarea" :rows="2" /></el-form-item>
        <el-form-item label="核实后的标准解答口径" required><el-input v-model="promoteForm.standardAnswer" type="textarea" :rows="5" placeholder="填写经过业务核实的权威解答，将自动生成标准 FAQ 文档并按知识库密级建索引" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="promoteVisible = false">取消</el-button>
        <el-button type="primary" :loading="promoting" @click="confirmPromote">生成 FAQ 并立即索引</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { feedbackApi, wecomNotifyApi } from '../../api/wecom'
import { kbApi } from '../../api/knowledge'

const activeTab = ref('feedback')
const summary = ref({})
const feedbacks = ref([])
const alertLogs = ref([])
const kbs = ref([])
const filters = ref({ status: 'all', rating: 'all' })
const scanningExpiry = ref(false)
const runningPatrol = ref(false)
const promoteVisible = ref(false)
const promoting = ref(false)
const promoteForm = ref({ id: '', knowledgeBaseId: '', title: '', question: '', standardAnswer: '' })

const formatTime = v => v ? new Date(v).toLocaleString() : '—'
const kbLabel = row => {
  if (row.kbName) return row.kbName
  if (row.knowledgeBaseId === '__ALL__') return '联合全部知识库'
  if (row.knowledgeBaseId === 'default') return '历史默认知识库'
  return row.knowledgeBaseId || '—'
}
const statusLabel = s => ({ open: '待处理', promoted: '已沉淀 FAQ', resolved: '已解决', ignored: '已忽略' }[s] || s)
const statusTag = s => ({ open: 'warning', promoted: 'success', resolved: 'info', ignored: 'info' }[s] || 'info')

const loadFeedbacks = async () => {
  const res = await feedbackApi.list({ status: filters.value.status, rating: filters.value.rating, limit: 100 })
  feedbacks.value = res.data || []
}

const loadAll = async () => {
  const [sumRes, kbRes, alertRes] = await Promise.all([
    feedbackApi.summary(30).catch(() => ({ data: {} })),
    kbApi.list().catch(() => ({ data: [] })),
    wecomNotifyApi.logs(50).catch(() => ({ data: [] }))
  ])
  summary.value = sumRes.data || {}
  kbs.value = kbRes.data || []
  alertLogs.value = alertRes.data || []
  await loadFeedbacks()
}
onMounted(loadAll)

const openPromote = row => {
  const q = row.question || ''
  const validKb = kbs.value.some(k => k.id === row.knowledgeBaseId)
  promoteForm.value = {
    id: row.id,
    knowledgeBaseId: validKb ? row.knowledgeBaseId : (kbs.value[0]?.id || ''),
    title: `FAQ：${q.slice(0, 36) || '常见业务问答'}`,
    question: q,
    standardAnswer: row.correction || ''
  }
  promoteVisible.value = true
}

const confirmPromote = async () => {
  if (!promoteForm.value.question.trim() || !promoteForm.value.standardAnswer.trim()) {
    return ElMessage.warning('请填写标准问题与核实后的标准解答')
  }
  promoting.value = true
  try {
    const res = await feedbackApi.promoteFaq(promoteForm.value.id, promoteForm.value)
    ElMessage.success(`FAQ 已同步写入知识库文档与 FAQ 专库（即时 0-Token 直出${res.data?.documentId ? ' · ' + res.data.documentId : ''}）`)
    promoteVisible.value = false
    await loadAll()
  } finally { promoting.value = false }
}

const markIgnored = async row => {
  await feedbackApi.update(row.id, { status: 'ignored' })
  ElMessage.success('已标记忽略')
  await loadAll()
}

const runExpiryScan = async () => {
  scanningExpiry.value = true
  try {
    const res = await wecomNotifyApi.scanExpiry()
    const d = res.data || {}
    ElMessage.success(`临期巡检完成：扫描 ${d.scanned || 0} 份（已逾期 ${d.expired || 0} / ≤7天紧急 ${d.urgent || 0} / ≤30天常规 ${d.warning || 0}）`)
    await loadAll()
  } finally { scanningExpiry.value = false }
}

const runOpsPatrol = async () => {
  runningPatrol.value = true
  try {
    const res = await wecomNotifyApi.opsPatrol()
    const d = res.data || {}
    ElMessage.success(`运维巡检完成：近1小时问答 ${d.recentTraces || 0} 次（失败 ${d.recentFailedTraces || 0}），解析失败文档 ${d.parseFailedDocuments || 0} 份`)
    await loadAll()
  } finally { runningPatrol.value = false }
}
</script>

<style scoped>
.fb-page { max-width: 1460px; margin: 0 auto; padding: 30px 40px 50px; color: var(--smartdoc-text, #102a43); }
.page-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 18px; }
.page-heading h1 { display: flex; align-items: center; gap: 10px; margin: 0; font-size: 26px; color: #102a43; }
.page-heading p { margin: 7px 0 0; color: #526a7e; font-size: 13px; }
.heading-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.metric-grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 12px; margin-bottom: 18px; }
.metric-card { padding: 16px 18px; border: 1px solid #d5e8f2; border-radius: 13px; background: rgba(255, 255, 255, .72); }
.metric-card span, .metric-card small { display: block; color: #8299ab; font-size: 12px; }
.metric-card strong { display: block; margin: 6px 0 3px; font-size: 24px; color: #1d3b55; }
.metric-card strong.warn { color: #b2704a; }
.metric-card strong.ok { color: #0b5e96; }
.metric-card strong em { font-style: normal; font-size: 13px; margin-left: 2px; }
.panel { padding: 18px 20px; border: 1px solid #d5e8f2; border-radius: 14px; background: rgba(255, 255, 255, .76); }
.filter-bar { display: flex; gap: 10px; margin-bottom: 14px; }
@media (max-width: 900px) { .metric-grid { grid-template-columns: repeat(2, 1fr); } .fb-page { padding: 20px 16px; } }
</style>
