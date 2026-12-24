<template>
  <AppShell active="monitor">
    <div class="monitor-page">
      <header class="page-heading">
        <div><h1><el-icon><DataLine /></el-icon>系统监控</h1><p>查看问答链路、模型调用、延迟、Token 消耗与系统健康状态</p></div>
        <div class="heading-actions">
          <el-select v-model="days" style="width:128px" @change="load"><el-option :value="1" label="最近 1 天" /><el-option :value="7" label="最近 7 天" /><el-option :value="30" label="最近 30 天" /><el-option :value="90" label="最近 90 天" /></el-select>
          <el-button :loading="loading" @click="loadAll"><el-icon><Refresh /></el-icon>刷新</el-button>
        </div>
      </header>

      <section class="metric-grid">
        <article class="metric-card"><div class="metric-icon green"><el-icon><ChatLineRound /></el-icon></div><div><span>问答次数</span><strong>{{ totals.traces || 0 }}</strong><small>{{ days }} 天统计</small></div></article>
        <article class="metric-card"><div class="metric-icon sage"><el-icon><CircleCheck /></el-icon></div><div><span>成功率</span><strong>{{ successRate }}<em>%</em></strong><small>成功 {{ totals.success || 0 }} · 失败 {{ totals.failed || 0 }}</small></div></article>
        <article class="metric-card"><div class="metric-icon sand"><el-icon><Timer /></el-icon></div><div><span>平均耗时</span><strong>{{ totals.avgDurationMs || 0 }}<em>ms</em></strong><small>从提问到回答完成</small></div></article>
        <article class="metric-card"><div class="metric-icon lilac"><el-icon><Coin /></el-icon></div><div><span>Token 消耗</span><strong>{{ Number(totals.promptTokens || 0) + Number(totals.completionTokens || 0) }}</strong><small>输入 {{ totals.promptTokens || 0 }} · 输出 {{ totals.completionTokens || 0 }}</small></div></article>
        <article class="metric-card"><div class="metric-icon rose"><el-icon><Monitor /></el-icon></div><div><span>AI 服务状态</span><strong class="health" :class="healthStatus">{{ healthStatus === 'UP' ? '运行中' : healthStatus }}</strong><small>实时健康检查</small></div></article>
      </section>

      <div class="monitor-layout">
        <section class="panel trend-panel">
          <div class="panel-heading"><div><h2>每日问答趋势</h2><p>成功与失败调用量</p></div><div class="legend"><span class="ok">成功</span><span class="fail">失败</span></div></div>
          <div v-if="!summary.trend?.length" class="empty-chart"><el-icon><DataLine /></el-icon><span>暂无问答 Trace，到工作台向知识库提问后会出现统计数据。</span></div>
          <div v-else class="bar-chart">
            <div v-for="item in summary.trend" :key="item.day" class="bar-col" :title="`${item.day}：成功 ${item.success}，失败 ${item.failed}`">
              <div class="bar-stack"><i class="fail-bar" :style="{ height: `${barHeight(item.failed)}%` }"></i><i class="ok-bar" :style="{ height: `${barHeight(item.success)}%` }"></i></div>
              <span>{{ item.day }}</span>
            </div>
          </div>
        </section>

        <section class="panel distribution-panel">
          <div class="panel-heading"><div><h2>路由分布</h2><p>按实际模型提供方统计</p></div></div>
          <div v-for="item in summary.byRoute || []" :key="item.provider" class="route-row">
            <span class="route-label"><i :class="item.provider"></i>{{ item.provider === 'local' ? '本地模型' : (item.provider === 'cloud' ? '云端模型' : item.provider) }}</span>
            <div class="route-track"><b :style="{ width: routePercent(item.traces) + '%' }" :class="item.provider"></b></div>
            <strong>{{ item.traces }}</strong>
          </div>
          <div v-if="!summary.byRoute?.length" class="empty-small">暂无路由记录</div>
          <div class="sensitivity-list">
            <span v-for="item in summary.bySensitivity || []" :key="item.level">{{ levelName(item.level) }} <b>{{ item.traces }}</b></span>
          </div>
        </section>
      </div>

      <div class="monitor-layout two">
        <section class="panel">
          <div class="panel-heading"><div><h2>按模型统计</h2><p>调用量、Token 与平均耗时</p></div></div>
          <el-table :data="summary.byModel || []" size="small" empty-text="暂无模型调用记录">
            <el-table-column prop="name" label="模型" min-width="160" />
            <el-table-column prop="traces" label="调用" width="72" />
            <el-table-column prop="tokens" label="Token" width="95" />
            <el-table-column label="平均耗时" width="105"><template #default="{ row }">{{ row.avgDurationMs }} ms</template></el-table-column>
          </el-table>
        </section>
        <section class="panel">
          <div class="panel-heading"><div><h2>按知识库统计</h2><p>定位主要问答来源</p></div></div>
          <el-table :data="summary.byKb || []" size="small" empty-text="暂无知识库问答">
            <el-table-column prop="name" label="知识库" min-width="160" />
            <el-table-column prop="traces" label="问答" width="72" />
            <el-table-column prop="tokens" label="Token" width="95" />
            <el-table-column label="平均耗时" width="105"><template #default="{ row }">{{ row.avgDurationMs }} ms</template></el-table-column>
          </el-table>
        </section>
      </div>

      <section class="panel traces-panel">
        <div class="panel-heading"><div><h2>最近问答链路</h2><p>点击一条查看问题、回答、路由与错误详情</p></div><el-select v-model="traceLimit" style="width:120px" @change="loadTraces"><el-option :value="20" label="最近 20 条" /><el-option :value="50" label="最近 50 条" /><el-option :value="100" label="最近 100 条" /></el-select></div>
        <el-table :data="traces" row-key="traceId" size="small" empty-text="暂无 Trace" @row-click="openTrace">
          <el-table-column label="时间" width="170"><template #default="{ row }">{{ formatTime(row.createdAt) }}</template></el-table-column>
          <el-table-column label="问题" min-width="270"><template #default="{ row }"><span class="trace-question">{{ row.question || '—' }}</span></template></el-table-column>
          <el-table-column label="知识库" min-width="140"><template #default="{ row }">{{ kbName(row.knowledgeBaseId) }}</template></el-table-column>
          <el-table-column label="路由" width="95"><template #default="{ row }"><span class="route-tag" :class="row.routeProvider">{{ row.routeProvider === 'local' ? '本地' : (row.routeProvider === 'cloud' ? '云端' : row.routeProvider || '—') }}</span></template></el-table-column>
          <el-table-column prop="modelName" label="模型" width="140" show-overflow-tooltip />
          <el-table-column label="耗时" width="95"><template #default="{ row }">{{ row.durationMs }} ms</template></el-table-column>
          <el-table-column label="状态" width="82"><template #default="{ row }"><span class="trace-status" :class="row.status">{{ row.status === 'success' ? '成功' : '失败' }}</span></template></el-table-column>
        </el-table>
      </section>
    </div>

    <el-drawer v-model="traceVisible" title="问答链路详情" size="620px">
      <template v-if="trace">
        <div class="trace-detail-head"><span class="trace-status" :class="trace.status">{{ trace.status === 'success' ? '成功' : '失败' }}</span><span>{{ formatTime(trace.created_at || trace.createdAt) }}</span></div>
        <el-descriptions :column="2" border size="small">
          <el-descriptions-item label="Trace ID" :span="2">{{ trace.trace_id || trace.traceId }}</el-descriptions-item>
          <el-descriptions-item label="知识库">{{ kbName(trace.knowledge_base_id || trace.knowledgeBaseId) }}</el-descriptions-item>
          <el-descriptions-item label="密级">{{ levelName(trace.sensitivity_level || trace.sensitivityLevel) }}</el-descriptions-item>
          <el-descriptions-item label="路由">{{ trace.route_provider === 'local' ? '本地模型（无云端回退）' : '云端模型' }}</el-descriptions-item>
          <el-descriptions-item label="模型">{{ trace.model_name || trace.modelName }}</el-descriptions-item>
          <el-descriptions-item label="耗时">{{ trace.duration_ms || trace.durationMs }} ms</el-descriptions-item>
          <el-descriptions-item label="Token">{{ Number(trace.prompt_tokens || trace.promptTokens || 0) + Number(trace.completion_tokens || trace.completionTokens || 0) }}</el-descriptions-item>
        </el-descriptions>
        <h3>用户问题</h3><div class="trace-text">{{ trace.question || '—' }}</div>
        <h3>助手回答</h3><div class="trace-text">{{ trace.answer || '（无回答）' }}</div>
        <template v-if="trace.error_message"><h3>错误信息</h3><div class="trace-error">{{ trace.error_stage ? `[${trace.error_stage}] ` : '' }}{{ trace.error_message }}</div></template>
      </template>
    </el-drawer>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import AppShell from '../../components/layout/AppShell.vue'
import { monitorApi } from '../../api/knowledge'
import { aiopsApi } from '../../api/aiops'

const days = ref(7)
const summary = ref({ totals: {}, trend: [], byModel: [], byKb: [], byRoute: [], bySensitivity: [] })
const traces = ref([])
const traceLimit = ref(50)
const loading = ref(false)
const healthStatus = ref('UNKNOWN')
const traceVisible = ref(false)
const trace = ref(null)
const totals = computed(() => summary.value.totals || {})
const successRate = computed(() => { const t = Number(totals.value.traces || 0); return t ? Math.round(Number(totals.value.success || 0) * 100 / t) : 0 })
const maxDay = computed(() => Math.max(1, ...(summary.value.trend || []).map(item => Number(item.success || 0) + Number(item.failed || 0))))
const barHeight = value => Math.round(Number(value || 0) * 100 / maxDay.value)
const routePercent = value => { const t = (summary.value.byRoute || []).reduce((sum, item) => sum + Number(item.traces || 0), 0); return t ? Math.max(4, Math.round(Number(value || 0) * 100 / t)) : 0 }
const levelName = level => ({ PUBLIC: '公开', INTERNAL: '内部', SENSITIVE: '敏感', RESTRICTED: '机密', unknown: '未知' }[level] || level || '未知')
const formatTime = value => value ? new Date(value).toLocaleString() : '—'
const kbName = id => summary.value.byKb?.find(k => k.knowledgeBaseId === id)?.name || id || '—'

const loadTraceData = async () => {
  const [summaryRes, traceRes] = await Promise.all([monitorApi.summary(days.value), monitorApi.traces(traceLimit.value)])
  summary.value = summaryRes.data || { totals: {}, trend: [], byModel: [], byKb: [], byRoute: [], bySensitivity: [] }
  traces.value = traceRes.data || []
}
const loadTraces = async () => { try { traces.value = (await monitorApi.traces(traceLimit.value)).data || [] } catch (_) { /* handled */ } }
const loadAll = async () => {
  loading.value = true
  try {
    await Promise.all([loadTraceData(), aiopsApi.healthCheck().then(r => { healthStatus.value = r.data?.status || 'UNKNOWN' }).catch(() => { healthStatus.value = 'DOWN' })])
  } finally { loading.value = false }
}
const load = async () => { loading.value = true; try { await loadTraceData() } finally { loading.value = false } }
const openTrace = async row => {
  try {
    const res = await monitorApi.trace(row.traceId)
    trace.value = res.data
    traceVisible.value = true
  } catch (_) { /* handled */ }
}
onMounted(loadAll)
</script>

<style scoped>
.monitor-page { max-width: 1500px; margin: 0 auto; padding: 32px 40px 50px; color: var(--smartdoc-text,#344038); }
.page-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 18px; margin-bottom: 19px; }.page-heading h1 { display: flex; align-items: center; gap: 11px; margin: 0; font-size: 28px; color: #303e35; }.page-heading h1 .el-icon { color: #4d6852; font-size: 29px; }.page-heading p { margin: 8px 0 0; color: #859186; font-size: 13px; }.heading-actions { display: flex; gap: 8px; align-items: center; }
.metric-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 12px; margin-bottom: 19px; }.metric-card { display: flex; align-items: center; gap: 12px; padding: 16px 15px; border: 1px solid #dae3d7; border-radius: 13px; background: rgba(255,253,249,.68); }.metric-icon { width: 38px; height: 38px; flex: 0 0 38px; display: grid; place-items: center; border-radius: 11px; font-size: 18px; }.metric-icon.green { background: #e8f1e3; color: #65825f; }.metric-icon.sage { background: #e7f0ee; color: #5f8480; }.metric-icon.sand { background: #f3ede0; color: #967f5a; }.metric-icon.lilac { background: #eee8f1; color: #7c6d90; }.metric-icon.rose { background: #f4e9e5; color: #9e6c5f; }.metric-card span,.metric-card small { display: block; color: #89998c; font-size: 11px; }.metric-card strong { display: block; margin: 4px 0 2px; color: #3c5141; font-size: 23px; }.metric-card strong em { font-style: normal; font-size: 11px; font-weight: 500; color: #8ca08b; margin-left: 3px; }.metric-card strong.health { font-size: 20px; }.metric-card strong.health.UP { color: #53805c; }.metric-card strong.health.DOWN { color: #a76559; }
.monitor-layout { display: grid; grid-template-columns: minmax(0,1.55fr) minmax(280px,.8fr); gap: 16px; margin-bottom: 16px; }.monitor-layout.two { grid-template-columns: 1fr 1fr; }.panel { padding: 19px 20px; border: 1px solid #dae3d7; border-radius: 15px; background: rgba(255,253,249,.72); }.panel-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; margin-bottom: 14px; }.panel-heading h2 { margin: 0; color: #405345; font-size: 15px; }.panel-heading p { margin: 4px 0 0; color: #95a196; font-size: 11px; }.legend { display: flex; gap: 12px; font-size: 11px; }.legend .ok:before,.legend .fail:before { content: ''; display: inline-block; width: 7px; height: 7px; margin-right: 4px; border-radius: 2px; background: #8cac85; }.legend .fail:before { background: #d5a18c; }
.empty-chart,.empty-small { display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 7px; min-height: 145px; color: #99a599; font-size: 12px; text-align: center; }.empty-chart .el-icon { font-size: 31px; color: #b5c3b3; }.bar-chart { display: flex; align-items: flex-end; gap: 7px; height: 165px; padding-top: 12px; overflow-x: auto; }.bar-col { flex: 1; min-width: 22px; height: 100%; display: flex; flex-direction: column; align-items: center; gap: 7px; color: #9ca79d; font-size: 10px; }.bar-stack { flex: 1; width: min(30px, 85%); display: flex; flex-direction: column; justify-content: flex-end; gap: 2px; }.bar-stack i { display: block; border-radius: 3px 3px 0 0; min-height: 0; }.fail-bar { background: #dca996; }.ok-bar { background: #91af8e; }
.route-row { display: flex; align-items: center; gap: 8px; margin-bottom: 10px; font-size: 12px; color: #607264; }.route-label { display: inline-flex; align-items: center; gap: 5px; width: 84px; }.route-label i { width: 6px; height: 6px; border-radius: 50%; background: #75a2a1; }.route-label i.local { background: #c48b74; }.route-track { flex: 1; height: 7px; border-radius: 9px; background: #edf0e8; overflow: hidden; }.route-track b { display: block; height: 100%; border-radius: 9px; background: #84aaa7; }.route-track b.local { background: #c7907c; }.sensitivity-list { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 16px; padding-top: 13px; border-top: 1px solid #e4ebe0; }.sensitivity-list span { padding: 4px 7px; border-radius: 6px; background: #f2f5ed; color: #8b9a8b; font-size: 10px; }.sensitivity-list b { color: #5b765d; margin-left: 3px; }
.trace-question { color: #53675a; font-size: 12px; }.route-tag { display: inline-block; padding: 3px 7px; border-radius: 5px; background: #e8f1ee; color: #5e8480; font-size: 11px; }.route-tag.local { background: #f4e9e2; color: #9a6d58; }.trace-status { display: inline-block; padding: 3px 7px; border-radius: 5px; background: #eaf3e5; color: #5d7c5e; font-size: 11px; }.trace-status.failed { background: #f6e9e4; color: #a06258; }
.trace-detail-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 14px; color: #98a398; font-size: 12px; }.trace-detail-head h3,.trace-detail-head + h3 { color: #4d6254; }.trace-detail-head ~ h3 { margin: 20px 0 8px; color: #4d6254; font-size: 14px; }.trace-text { padding: 12px 14px; border-radius: 10px; background: #f6f5ef; color: #536657; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; line-height: 1.75; }.trace-error { padding: 12px 14px; border-radius: 10px; background: #f8ebe5; color: #9b6255; white-space: pre-wrap; font-size: 12px; line-height: 1.75; }
@media(max-width:1100px){.metric-grid{grid-template-columns:repeat(3,1fr)}}@media(max-width:850px){.monitor-page{padding:22px 15px}.monitor-layout,.monitor-layout.two{grid-template-columns:1fr}.metric-grid{grid-template-columns:repeat(2,1fr)}.page-heading{flex-direction:column}.metric-card strong{font-size:19px}}
</style>
