<template>
  <AppShell active="governance">
    <div class="gov-page">
      <header class="page-heading">
        <div><h1><el-icon><Stamp /></el-icon>文档治理</h1><p>管理受控文档的审核、发布、有效期与检索资格</p></div>
        <el-button @click="loadAll"><el-icon><Refresh /></el-icon>刷新台账</el-button>
      </header>

      <section class="gov-stats">
        <button v-for="item in summaryCards" :key="item.key" type="button" class="stat-card" :class="{ active: statusFilter === item.key }" @click="statusFilter = item.key">
          <span>{{ item.label }}</span><strong>{{ item.count }}</strong><small>{{ item.hint }}</small>
        </button>
      </section>

      <section class="gov-panel">
        <div class="filters">
          <el-select v-model="kbFilter" clearable filterable placeholder="全部知识库" style="width: 190px" @change="loadLedger">
            <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
          </el-select>
          <el-select v-model="statusFilter" placeholder="全部状态" style="width: 135px">
            <el-option label="全部状态" value="all" /><el-option label="30天内到期" value="expiring" /><el-option v-for="item in states" :key="item.value" :label="item.label" :value="item.value" />
          </el-select>
          <el-select v-model="expiringDays" clearable placeholder="到期筛选" style="width: 135px">
            <el-option v-for="d in [7, 30, 90]" :key="d" :label="`${d} 天内到期`" :value="d" />
          </el-select>
          <el-input v-model="keyword" clearable placeholder="搜索文号、标题或责任人" style="width: 245px; margin-left: auto"><template #prefix><el-icon><Search /></el-icon></template></el-input>
          <el-button :disabled="!selectedRows.length" @click="batchOwnerVisible = true">批量指派责任人{{ selectedRows.length ? ` (${selectedRows.length})` : '' }}</el-button>
        </div>
        <div v-if="loading" class="table-loading"><el-icon class="is-loading"><Loading /></el-icon>正在加载治理台账…</div>
        <div v-else-if="!filteredRows.length" class="empty-ledger">
          <el-icon><Files /></el-icon><h3>没有符合条件的文档</h3><p>上传文档后会自动登记到治理台账，可在这里提交审核、发布或调整有效期。</p>
        </div>
        <el-table v-else :data="pagedRows" row-key="documentId" @selection-change="rows => selectedRows = rows">
          <el-table-column type="selection" width="42" />
          <el-table-column label="文档" min-width="300">
            <template #default="{ row }">
              <button type="button" class="doc-link" @click="openDoc(row)"><span class="doc-badge"><el-icon><Document /></el-icon></span><span><strong>{{ row.title || '未命名文档' }}</strong><small>{{ row.docNo }} · {{ row.kbName || '未归属知识库' }}</small></span></button>
            </template>
          </el-table-column>
          <el-table-column prop="docVersion" label="版本" width="85" />
          <el-table-column label="状态" width="110"><template #default="{ row }"><span class="state-badge" :class="row.status">{{ stateLabel(row.status) }}</span></template></el-table-column>
          <el-table-column label="检索资格" width="140">
            <template #default="{ row }"><span class="retrieval-badge" :class="{ off: !row.retrievable }"><i></i>{{ row.retrievable ? '可参与检索' : '已退出检索' }}</span></template>
          </el-table-column>
          <el-table-column label="责任人" width="115"><template #default="{ row }">{{ row.ownerName || '未指派' }}</template></el-table-column>
          <el-table-column label="生效期" width="195"><template #default="{ row }">{{ dateText(row.effectiveFrom) }}<span class="date-sep"> → </span>{{ dateText(row.effectiveTo) }}</template></el-table-column>
          <el-table-column label="操作" width="100" fixed="right"><template #default="{ row }"><el-button text type="primary" size="small" @click="openReview(row)">治理</el-button></template></el-table-column>
        </el-table>
        <div v-if="filteredRows.length" class="pagination-row">
          <span>共 {{ filteredRows.length }} 份受控文档</span>
          <el-pagination v-model:current-page="page" v-model:page-size="pageSize" :total="filteredRows.length" :page-sizes="[10, 20, 50, 100]" layout="prev, pager, next, sizes" background small />
        </div>
      </section>
    </div>

    <el-drawer v-model="drawerVisible" size="620px" class="gov-drawer" destroy-on-close>
      <template #header><div class="drawer-title"><span>文档治理</span><span v-if="current" class="state-badge" :class="current.status">{{ stateLabel(current.status) }}</span></div></template>
      <template v-if="current">
        <div class="drawer-doc-head">
          <div class="doc-badge large"><el-icon><Document /></el-icon></div>
          <div><strong>{{ current.title }}</strong><span>{{ current.docNo }} · {{ current.kbName || '未归属知识库' }} · 当前 {{ current.docVersion }}</span></div>
          <el-button text type="primary" @click="openDoc(current)">打开文档</el-button>
        </div>
        <div class="retrieval-callout" :class="{ off: !current.retrievable }">
          <el-icon><CircleCheck v-if="current.retrievable" /><Warning v-else /></el-icon>
          <span>{{ current.retrievable ? '该文档已发布且在有效期内，可以进入问答检索。' : '该文档当前不会进入问答检索。只有已发布且在有效期内的文档会作为回答来源。' }}</span>
        </div>

        <section class="drawer-section">
          <h3>文档元数据</h3>
          <div class="form-grid">
            <label>文号 <el-input v-model="form.docNo" maxlength="100" /></label>
            <label>版本 <el-input v-model="form.docVersion" maxlength="32" /></label>
            <label>生效日期 <el-date-picker v-model="form.effectiveFrom" type="date" value-format="YYYY-MM-DD" placeholder="选择生效日期" style="width:100%" /></label>
            <label>失效日期 <el-date-picker v-model="form.effectiveTo" type="date" value-format="YYYY-MM-DD" placeholder="长期有效可留空" style="width:100%" /></label>
            <label class="full">文档责任人<el-select v-model="form.ownerUserId" clearable filterable placeholder="选择责任人" style="width:100%"><el-option v-for="u in users" :key="u.id" :label="`${u.nickname || u.username} (${u.username})`" :value="String(u.id)" /></el-select></label>
          </div>
          <div class="drawer-actions"><el-button :loading="savingMeta" @click="saveMeta">保存元数据</el-button></div>
        </section>

        <section class="drawer-section">
          <h3>状态流程</h3>
          <p class="flow-hint">{{ flowHint }}</p>
          <el-form label-position="top" class="transition-form">
            <el-form-item v-if="showReason" label="原因（必填）"><el-input v-model="transitionReason" type="textarea" :rows="2" maxlength="500" placeholder="请填写驳回或停用原因" /></el-form-item>
            <div class="transition-buttons">
              <el-button v-if="current.status === 'draft'" type="primary" :loading="transitioning" @click="doTransition('submit_review')">提交审核</el-button>
              <template v-if="current.status === 'in_review'">
                <el-button type="primary" :loading="transitioning" @click="doTransition('approve')">审核通过并发布</el-button>
                <el-button type="danger" plain :loading="transitioning" @click="doTransition('reject')">驳回至草稿</el-button>
              </template>
              <template v-if="current.status === 'published'">
                <el-button type="warning" plain :loading="transitioning" @click="doTransition('deactivate')">停用 / 失效</el-button>
                <el-button plain :loading="transitioning" @click="doTransition('new_version')">标记为被替代</el-button>
              </template>
              <template v-if="['expired','superseded'].includes(current.status)">
                <el-button :loading="transitioning" @click="doTransition('archive')">归档</el-button>
              </template>
              <span v-if="!actionable" class="no-action">当前状态没有可执行操作</span>
            </div>
          </el-form>
        </section>
        <p class="drawer-footnote">受控文档正文只读。需要修改正文时，请在本知识库上传同名新版本；审核通过后旧版本会自动变为“已被替代”。</p>
      </template>
    </el-drawer>

    <el-dialog v-model="batchOwnerVisible" title="批量指派文档责任人" width="440px">
      <p class="dialog-hint">将为选中的 {{ selectedRows.length }} 份文档设置责任人。</p>
      <el-select v-model="batchOwnerId" clearable filterable placeholder="选择责任人" style="width:100%"><el-option v-for="u in users" :key="u.id" :label="`${u.nickname || u.username} (${u.username})`" :value="String(u.id)" /></el-select>
      <template #footer><el-button @click="batchOwnerVisible = false">取消</el-button><el-button type="primary" :loading="batchSaving" @click="saveBatchOwner">确认指派</el-button></template>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { governanceApi, kbApi } from '../../api/knowledge'

const route = useRoute()
const router = useRouter()
const rows = ref([])
const kbs = ref([])
const users = ref([])
const loading = ref(false)
const kbFilter = ref(route.query.kbId || '')
const statusFilter = ref('all')
const expiringDays = ref(null)
const keyword = ref('')
const page = ref(1)
const pageSize = ref(20)
const selectedRows = ref([])
const drawerVisible = ref(false)
const current = ref(null)
const form = ref({ docNo: '', docVersion: '', effectiveFrom: '', effectiveTo: '', ownerUserId: '' })
const savingMeta = ref(false)
const transitioning = ref(false)
const transitionReason = ref('')
const batchOwnerVisible = ref(false)
const batchOwnerId = ref('')
const batchSaving = ref(false)

const states = [
  { value: 'draft', label: '草稿' }, { value: 'in_review', label: '待审核' }, { value: 'published', label: '已发布' },
  { value: 'expired', label: '已过期' }, { value: 'superseded', label: '已被替代' }, { value: 'archived', label: '已归档' }
]
const stateLabels = Object.fromEntries(states.map(s => [s.value, s.label]))
const stateLabel = value => stateLabels[value] || value
const dateText = value => value ? String(value).slice(0, 10) : '长期'
const summaryCards = computed(() => [
  { key: 'all', label: '全部受控文档', count: rows.value.length, hint: '所有已登记文档' },
  { key: 'in_review', label: '待审核', count: rows.value.filter(r => r.status === 'in_review').length, hint: '等待审核发布' },
  { key: 'published', label: '已发布', count: rows.value.filter(r => r.status === 'published').length, hint: '其中 ' + rows.value.filter(r => r.status === 'published' && r.retrievable).length + ' 份正在参与检索' },
  { key: 'expiring', label: '30天内到期', count: soonRows(30).length, hint: '需要及时复核或更新' },
  { key: 'expired', label: '已过期', count: rows.value.filter(r => r.status === 'expired').length, hint: '已退出检索' }
])
const filteredRows = computed(() => {
  const text = keyword.value.trim().toLowerCase()
  return rows.value.filter(row => {
    if (kbFilter.value && row.knowledgeBaseId !== kbFilter.value) return false
    if (statusFilter.value !== 'all') {
      if (statusFilter.value === 'expiring') { if (!soonRows(30).some(r => r.documentId === row.documentId)) return false }
      else if (row.status !== statusFilter.value) return false
    }
    if (expiringDays.value) {
      if (!row.effectiveTo || row.status !== 'published') return false
      const end = new Date(String(row.effectiveTo).slice(0, 10) + 'T23:59:59')
      const left = (end - new Date()) / 86400000
      if (left < 0 || left > expiringDays.value) return false
    }
    if (text && !`${row.title || ''} ${row.docNo || ''} ${row.ownerName || ''} ${row.kbName || ''}`.toLowerCase().includes(text)) return false
    return true
  })
})
const pagedRows = computed(() => filteredRows.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value))
const showReason = computed(() => ['in_review', 'published'].includes(current.value?.status))
const actionable = computed(() => ['draft', 'in_review', 'published', 'expired', 'superseded'].includes(current.value?.status))
const flowHint = computed(() => {
  switch (current.value?.status) {
    case 'draft': return '草稿状态可编辑元数据；提交审核后进入待审核。'
    case 'in_review': return '审核通过前请填写生效日期。驳回时必须填写原因。'
    case 'published': return '已发布文档正在按有效期参与检索；停用或失效后立即退出检索。'
    case 'expired': return '已过期文档不参与检索，有效期满 90 天后可归档。'
    case 'superseded': return '已被同文号新版本替代，可归档。'
    default: return '当前文档已归档，不再参与检索。'
  }
})
function soonRows(days) {
  const now = new Date()
  return rows.value.filter(row => {
    if (row.status !== 'published' || !row.effectiveTo) return false
    const end = new Date(String(row.effectiveTo).slice(0, 10) + 'T23:59:59')
    const left = (end - now) / 86400000
    return left >= 0 && left <= days
  })
}
const loadAll = async () => {
  loading.value = true
  try {
    const [ledgerRes, kbRes, userRes] = await Promise.all([governanceApi.ledger(kbFilter.value ? { kbId: kbFilter.value } : {}), kbApi.list(), governanceApi.users()])
    rows.value = ledgerRes.data || []
    kbs.value = kbRes.data || []
    users.value = userRes.data || []
  } finally { loading.value = false }
}
const loadLedger = async () => { const res = await governanceApi.ledger(kbFilter.value ? { kbId: kbFilter.value } : {}); rows.value = res.data || []; page.value = 1 }
onMounted(loadAll)
watch([statusFilter, expiringDays, keyword, pageSize], () => { page.value = 1 })

const openDoc = row => router.push(`/editor/${row.documentId}`)
const openReview = row => {
  current.value = row
  form.value = {
    docNo: row.docNo || '', docVersion: row.docVersion || '',
    effectiveFrom: row.effectiveFrom ? String(row.effectiveFrom).slice(0, 10) : (row.status === 'in_review' ? new Date().toISOString().slice(0, 10) : ''),
    effectiveTo: row.effectiveTo ? String(row.effectiveTo).slice(0, 10) : '',
    ownerUserId: row.ownerUserId == null ? '' : String(row.ownerUserId)
  }
  transitionReason.value = ''
  drawerVisible.value = true
}
const refreshCurrent = () => {
  const updated = rows.value.find(r => r.documentId === current.value?.documentId)
  if (updated) current.value = updated
}
const saveMeta = async () => {
  savingMeta.value = true
  try {
    const body = { ...form.value, ownerUserId: form.value.ownerUserId || null }
    await governanceApi.update(current.value.documentId, body)
    ElMessage.success('文档元数据已保存')
    await loadAll()
    refreshCurrent()
  } finally { savingMeta.value = false }
}
const doTransition = async action => {
  if (['reject', 'deactivate'].includes(action) && !transitionReason.value.trim()) { ElMessage.warning('请填写原因'); return }
  if (action === 'approve' && !form.value.effectiveFrom) { ElMessage.warning('审核通过前请填写生效日期'); return }
  transitioning.value = true
  try {
    await governanceApi.transition(current.value.documentId, { action, reason: transitionReason.value, effectiveFrom: form.value.effectiveFrom || null, effectiveTo: form.value.effectiveTo || null })
    ElMessage.success('治理状态已更新')
    transitionReason.value = ''
    await loadAll()
    refreshCurrent()
  } finally { transitioning.value = false }
}
const saveBatchOwner = async () => {
  batchSaving.value = true
  try {
    for (const row of selectedRows.value) await governanceApi.update(row.documentId, { ownerUserId: batchOwnerId.value || null })
    ElMessage.success(`已为 ${selectedRows.value.length} 份文档更新责任人`)
    batchOwnerVisible.value = false
    await loadAll()
  } finally { batchSaving.value = false }
}
</script>

<style scoped>
.gov-page { max-width: 1540px; margin: 0 auto; padding: 32px 40px 48px; color: var(--smartdoc-text, #344038); }
.page-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 18px; margin-bottom: 22px; }.page-heading h1 { display: flex; align-items: center; gap: 11px; margin: 0; font-size: 28px; color: #303e35; }.page-heading h1 .el-icon { color: #4d6852; font-size: 29px; }.page-heading p { margin: 8px 0 0; color: #859186; font-size: 13px; }
.gov-stats { display: grid; grid-template-columns: repeat(5, 1fr); gap: 12px; margin-bottom: 20px; }.stat-card { padding: 15px 17px; border: 1px solid #d9e2d6; border-radius: 12px; background: rgba(255,253,249,.66); text-align: left; color: #6c7c6f; font: inherit; cursor: pointer; }.stat-card:hover,.stat-card.active { border-color: #a9bda7; background: #f8fbf4; }.stat-card span,.stat-card small { display: block; }.stat-card span { font-size: 12px; }.stat-card strong { display: block; margin: 8px 0 3px; font-size: 24px; color: #3e5644; }.stat-card small { color: #9ba79b; font-size: 11px; }
.gov-panel { padding: 18px 20px 14px; border: 1px solid #dae3d7; border-radius: 15px; background: rgba(255,253,249,.72); }.filters { display: flex; flex-wrap: wrap; align-items: center; gap: 9px; margin-bottom: 12px; }
.doc-link { display: flex; align-items: center; gap: 9px; border: 0; background: transparent; color: #415346; text-align: left; font: inherit; cursor: pointer; }.doc-badge { width: 30px; height: 30px; flex: 0 0 30px; display: grid; place-items: center; border-radius: 8px; background: #eef3e8; color: #6b836c; }.doc-badge.large { width: 38px; height: 38px; flex-basis: 38px; font-size: 18px; }.doc-link strong,.doc-link small { display: block; }.doc-link strong { font-size: 13px; }.doc-link small { margin-top: 3px; color: #94a095; font-size: 11px; }.doc-link:hover strong { color: #537158; }
.state-badge { display: inline-block; padding: 4px 8px; border-radius: 6px; background: #eaf2e6; color: #5d785f; font-size: 11px; white-space: nowrap; }.state-badge.draft { background: #f1eee4; color: #88795e; }.state-badge.in_review { background: #f7edda; color: #97763f; }.state-badge.expired,.state-badge.superseded,.state-badge.archived { background: #f2e8e5; color: #956c61; }
.retrieval-badge { display: inline-flex; align-items: center; gap: 5px; color: #5d7b61; font-size: 11px; }.retrieval-badge i { width: 6px; height: 6px; border-radius: 50%; background: currentColor; }.retrieval-badge.off { color: #a0958d; }.date-sep { color: #b6bcb3; }
.pagination-row { display: flex; justify-content: space-between; align-items: center; gap: 10px; margin-top: 14px; color: #95a096; font-size: 12px; }.table-loading,.empty-ledger { padding: 65px 20px; text-align: center; color: #8f9d91; }.table-loading .el-icon { margin-right: 7px; }.empty-ledger > .el-icon { font-size: 36px; color: #b1bfae; }.empty-ledger h3 { margin: 10px 0 5px; color: #5e705f; }.empty-ledger p { margin: 0; font-size: 12px; }
.drawer-title { display: flex; align-items: center; gap: 10px; font-weight: 700; color: #3d4f42; }.drawer-doc-head { display: flex; align-items: center; gap: 10px; margin-bottom: 15px; }.drawer-doc-head > div:nth-child(2) { min-width: 0; flex: 1; }.drawer-doc-head strong,.drawer-doc-head span { display: block; overflow: hidden; text-overflow: ellipsis; }.drawer-doc-head strong { color: #3e5043; font-size: 14px; }.drawer-doc-head span { margin-top: 4px; color: #95a096; font-size: 11px; }
.retrieval-callout { display: flex; align-items: flex-start; gap: 8px; padding: 11px 13px; border-radius: 10px; background: #edf4e8; color: #58745c; font-size: 12px; line-height: 1.6; }.retrieval-callout.off { background: #f6ece7; color: #957061; }
.drawer-section { margin-top: 23px; padding-top: 18px; border-top: 1px solid #e1e8dd; }.drawer-section h3 { margin: 0 0 13px; color: #425446; font-size: 14px; }.form-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }.form-grid label { color: #7e8e81; font-size: 12px; }.form-grid label.full { grid-column: 1 / -1; }.form-grid .el-input,.form-grid .el-select,.form-grid .el-date-editor { margin-top: 6px; }.full { grid-column: 1 / -1; }.drawer-actions { display: flex; justify-content: flex-end; margin-top: 14px; }.flow-hint { margin: -4px 0 14px; color: #8e9c90; font-size: 12px; line-height: 1.6; }.transition-buttons { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }.no-action { color: #a0aaa0; font-size: 12px; }.drawer-footnote { margin: 22px 0 0; padding: 11px 13px; border-radius: 9px; background: #f6f5ef; color: #93a095; font-size: 11px; line-height: 1.7; }.dialog-hint { margin: 0 0 12px; color: #7d8b7f; font-size: 13px; }
@media(max-width:1100px){.gov-stats{grid-template-columns:repeat(3,1fr)}}@media(max-width:760px){.gov-page{padding:22px 15px}.gov-stats{grid-template-columns:repeat(2,1fr)}.page-heading{flex-direction:column}.filters .el-input{width:100%!important;margin-left:0!important}.form-grid{grid-template-columns:1fr}}
</style>
