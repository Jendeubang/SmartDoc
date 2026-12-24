<template>
  <AppShell active="audit">
    <div class="audit-page">
      <header class="page-heading">
        <div><h1><el-icon><DocumentChecked /></el-icon>日志审计</h1><p>查询知识库、文档、治理和模型路由的关键操作记录</p></div>
        <el-button @click="load"><el-icon><Refresh /></el-icon>刷新日志</el-button>
      </header>
      <section class="audit-panel">
        <div class="filters">
          <el-input v-model="filters.keyword" clearable placeholder="操作内容、对象或操作者" style="width:235px" @keyup.enter="search"><template #prefix><el-icon><Search /></el-icon></template></el-input>
          <el-select v-model="filters.action" clearable filterable placeholder="全部动作" style="width:215px"><el-option v-for="(label,value) in actionLabels" :key="value" :label="label" :value="value" /></el-select>
          <el-select v-model="filters.outcome" clearable placeholder="全部结果" style="width:125px"><el-option label="成功" value="success" /><el-option label="失败" value="failed" /></el-select>
          <el-date-picker v-model="dateRange" type="daterange" unlink-panels value-format="YYYY-MM-DD" range-separator="至" start-placeholder="开始日期" end-placeholder="结束日期" style="width:260px" />
          <el-button type="primary" plain class="query-button" @click="search">查询</el-button>
        </div>
        <div class="result-count">共 {{ total }} 条审计记录</div>
        <div v-if="loading" class="empty-state"><el-icon class="is-loading"><Loading /></el-icon>正在加载审计日志…</div>
        <div v-else-if="!records.length" class="empty-state"><el-icon><Tickets /></el-icon><h3>暂无审计记录</h3><p>知识库创建、文档变更、治理操作和路由配置修改会记录在这里。</p></div>
        <el-table v-else :data="records" row-key="id" class="audit-table">
          <el-table-column label="时间" width="172"><template #default="{ row }">{{ formatTime(row.createdAt) }}</template></el-table-column>
          <el-table-column label="操作者" width="142"><template #default="{ row }"><span class="actor"><el-avatar :size="24">{{ String(row.actorName || row.actorUserId || '?').charAt(0).toUpperCase() }}</el-avatar>{{ row.actorName || row.actorUserId || '系统' }}</span></template></el-table-column>
          <el-table-column label="动作" min-width="215"><template #default="{ row }"><span class="action-label">{{ actionLabels[row.action] || row.action }}</span></template></el-table-column>
          <el-table-column label="对象" min-width="150"><template #default="{ row }"><span class="target"><strong>{{ targetLabels[row.targetType] || row.targetType || '—' }}</strong><small>{{ shortId(row.targetId) }}</small></span></template></el-table-column>
          <el-table-column label="来源" width="145"><template #default="{ row }">{{ row.clientIp || '—' }}</template></el-table-column>
          <el-table-column label="结果" width="85"><template #default="{ row }"><span class="outcome" :class="row.outcome">{{ row.outcome === 'success' ? '成功' : row.outcome }}</span></template></el-table-column>
          <el-table-column label="操作" width="80" fixed="right"><template #default="{ row }"><el-button text type="primary" size="small" @click="openDetail(row)">详情</el-button></template></el-table-column>
        </el-table>
        <div v-if="records.length" class="pagination-row"><span>第 {{ page }} 页</span><el-pagination v-model:current-page="page" v-model:page-size="size" :total="total" :page-sizes="[10,20,50,100]" layout="prev, pager, next, sizes" background small @current-change="load" @size-change="search" /></div>
      </section>
    </div>
    <el-drawer v-model="detailVisible" title="审计记录详情" size="560px">
      <template v-if="selected">
        <el-descriptions :column="1" border>
          <el-descriptions-item label="时间">{{ formatTime(selected.createdAt) }}</el-descriptions-item>
          <el-descriptions-item label="操作者">{{ selected.actorName || selected.actorUserId || '系统' }}（{{ selected.actorRole || '—' }}）</el-descriptions-item>
          <el-descriptions-item label="动作">{{ actionLabels[selected.action] || selected.action }} <span class="raw-action">{{ selected.action }}</span></el-descriptions-item>
          <el-descriptions-item label="对象">{{ targetLabels[selected.targetType] || selected.targetType }} / {{ selected.targetId || '—' }}</el-descriptions-item>
          <el-descriptions-item label="方法">{{ selected.requestMethod || '—' }}</el-descriptions-item>
          <el-descriptions-item label="路径">{{ selected.requestPath || '—' }}</el-descriptions-item>
          <el-descriptions-item label="来源 IP">{{ selected.clientIp || '—' }}</el-descriptions-item>
          <el-descriptions-item label="结果">{{ selected.outcome }}</el-descriptions-item>
        </el-descriptions>
        <h3 class="detail-title">操作详情</h3>
        <pre class="detail-json">{{ prettyDetail(selected) }}</pre>
      </template>
    </el-drawer>
  </AppShell>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import AppShell from '../../components/layout/AppShell.vue'
import { auditApi } from '../../api/knowledge'

const records = ref([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const loading = ref(false)
const filters = ref({ keyword: '', action: '', outcome: '' })
const dateRange = ref([])
const detailVisible = ref(false)
const selected = ref(null)

const actionLabels = {
  KB_CREATE: '创建知识库', KB_UPDATE: '修改知识库', KB_DELETE: '删除知识库',
  KB_SENSITIVITY_CHANGE: '修改知识库密级', KB_REINDEX_COMPLETE: '完成重建索引',
  DOCUMENT_CREATE: '创建文档', DOCUMENT_DELETE: '删除文档',
  GOVERNANCE_METADATA_UPDATE: '修改治理信息', GOVERNANCE_SUBMIT_REVIEW: '提交审核',
  GOVERNANCE_APPROVE: '审核通过', GOVERNANCE_REJECT: '驳回草稿', GOVERNANCE_DEACTIVATE: '停用/失效',
  GOVERNANCE_NEW_VERSION: '标记为被替代', GOVERNANCE_ARCHIVE: '归档',
  HYBRID_CONFIG_UPDATE: '修改混合路由配置'
}
const targetLabels = { knowledge_base: '知识库', document: '文档', hybrid_routing_config: '路由配置' }
const formatTime = value => value ? new Date(value).toLocaleString() : '—'
const shortId = id => !id ? '—' : id.length > 24 ? `${id.slice(0, 12)}…${id.slice(-6)}` : id
const prettyDetail = row => {
  try {
    const value = row.detail ?? (row.detailJson ? JSON.parse(row.detailJson) : {})
    return JSON.stringify(value, null, 2)
  } catch (_) { return row.detailJson || '{}' }
}
const load = async () => {
  loading.value = true
  try {
    const params = { page: page.value, size: size.value, keyword: filters.value.keyword || undefined, action: filters.value.action || undefined, outcome: filters.value.outcome || undefined }
    if (dateRange.value?.length === 2) { params.from = dateRange.value[0]; params.to = dateRange.value[1] }
    const res = await auditApi.logs(params)
    records.value = res.data?.records || []
    total.value = res.data?.total || 0
  } finally { loading.value = false }
}
const search = () => { page.value = 1; load() }
const openDetail = row => { selected.value = row; detailVisible.value = true }
onMounted(load)
</script>

<style scoped>
.audit-page { max-width: 1500px; margin: 0 auto; padding: 32px 40px 48px; color: var(--smartdoc-text,#344038); }
.page-heading { display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 21px; }.page-heading h1 { display: flex; align-items: center; gap: 11px; margin: 0; font-size: 28px; color: #303e35; }.page-heading h1 .el-icon { color: #4d6852; font-size: 29px; }.page-heading p { margin: 8px 0 0; color: #859186; font-size: 13px; }
.audit-panel { padding: 18px 20px 15px; border: 1px solid #dae3d7; border-radius: 15px; background: rgba(255,253,249,.72); }.filters { display: flex; flex-wrap: wrap; gap: 9px; align-items: center; }.result-count { margin: 15px 0 5px; color: #94a094; font-size: 12px; }
.actor { display: inline-flex; align-items: center; gap: 7px; color: #536457; font-size: 12px; }.actor .el-avatar { background: #e5eee1; color: #628061; font-size: 11px; }.action-label { color: #405345; font-weight: 600; font-size: 12px; }.target strong,.target small { display: block; }.target strong { color: #596b5c; font-size: 12px; }.target small { margin-top: 3px; color: #9aa59b; font-size: 11px; }
.query-button { color: #fff !important; background: #55705a !important; border-color: #55705a !important; }
.outcome { display: inline-block; padding: 3px 7px; border-radius: 5px; background: #edf4e8; color: #5e7b5f; font-size: 11px; }.outcome.failed { background: #f6ebe7; color: #9d6a5f; }
.pagination-row { display: flex; justify-content: space-between; align-items: center; margin-top: 14px; color: #9aa49b; font-size: 12px; }.empty-state { padding: 65px 20px; text-align: center; color: #909d91; }.empty-state > .el-icon { font-size: 36px; color: #b0beb0; }.empty-state h3 { margin: 10px 0 5px; color: #5f7161; }.empty-state p { margin: 0; font-size: 12px; }
.raw-action { margin-left: 8px; color: #a0aaa1; font-size: 11px; }.detail-title { margin: 22px 0 9px; color: #4e6252; font-size: 14px; }.detail-json { margin: 0; padding: 15px; border-radius: 10px; background: #f5f5ef; color: #596a5b; white-space: pre-wrap; word-break: break-word; font-size: 12px; line-height: 1.7; }
@media(max-width:800px){.audit-page{padding:22px 15px}.page-heading{flex-direction:column;gap:12px}.filters{display:grid;grid-template-columns:1fr 1fr}.filters>*{width:100%!important}}
</style>
