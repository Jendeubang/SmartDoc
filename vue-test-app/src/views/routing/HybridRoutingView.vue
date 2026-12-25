<template>
  <AppShell active="routing">
    <div class="routing-page">
      <header class="page-heading">
        <div><h1><el-icon><Connection /></el-icon>混合部署路由</h1></div>
        <el-button @click="loadAll"><el-icon><Refresh /></el-icon>刷新</el-button>
      </header>

      <div class="routing-layout">
        <section class="policy-card">
          <div class="card-heading"><div><h2>路由策略与本地模型</h2></div><span class="status-pill" :class="{ off: !form.cloudEnabled }">{{ form.cloudEnabled ? '云端通道启用' : '云端通道关闭' }}</span></div>
          <el-form label-position="top" class="routing-form">
            <div class="form-row">
              <div class="row-main"><strong>允许非敏感数据使用云端 API</strong><small>关闭后所有知识库都只能使用本地模型；本地不可用时不会自动回退云端。</small></div>
              <el-switch v-model="form.cloudEnabled" />
            </div>
            <div class="form-grid">
              <el-form-item label="允许走云的最高密级">
                <el-select v-model="form.cloudAllowedMaxLevel" style="width:100%">
                  <el-option label="仅 PUBLIC（公开）" value="PUBLIC" />
                  <el-option label="PUBLIC + INTERNAL（公开、内部）" value="INTERNAL" />
                </el-select>
              </el-form-item>
              <el-form-item label="本地对话模型（Ollama）">
                <el-input v-model="form.localChatModel" placeholder="例如 qwen2.5:3b" />
              </el-form-item>
            </div>
            <el-form-item label="本地对话服务地址">
              <el-input v-model="form.localChatBaseUrl" placeholder="http://host.docker.internal:11434" />
              <span class="field-hint">Docker 中的 AI 服务访问宿主机 Ollama 时通常使用 host.docker.internal；禁止配置公网云端地址。</span>
            </el-form-item>
            <div class="form-grid">
              <el-form-item label="本地向量模型（Ollama）">
                <el-input v-model="form.localEmbeddingModel" placeholder="例如 qwen2.5:3b" />
              </el-form-item>
              <el-form-item label="本地向量服务地址">
                <el-input v-model="form.localEmbeddingBaseUrl" placeholder="http://host.docker.internal:11434" />
              </el-form-item>
            </div>
            <div class="form-row">
              <div class="row-main"><strong>涉密知识库强制要求本地向量接口</strong><small>关闭时若本地 qwen2.5:3b 未开启 --embeddings，涉密库自动使用纯本地 BM25 + 本地 qwen2.5:3b 推理（同样 0 数据出域）；开启后向量接口不可用会直接拦截入库。</small></div>
              <el-switch v-model="form.localEmbeddingRequired" />
            </div>
            <div class="test-row">
              <el-button :loading="testing" @click="testLocal"><el-icon><Connection /></el-icon>测试本地服务</el-button>
              <span v-if="testResult" class="test-result" :class="{ ok: testResult.available }"><el-icon><CircleCheck v-if="testResult.available" /><Warning v-else /></el-icon>{{ testResult.message }}</span>
            </div>
            <div class="save-row"><span>最近更新：{{ config?.updatedAt ? new Date(config.updatedAt).toLocaleString() : '—' }}</span><el-button type="primary" :loading="saving" @click="save">保存路由策略</el-button></div>
          </el-form>
        </section>

        <aside class="policy-explainer">
          <h2>四级密级规则</h2>
          <div v-for="level in levels" :key="level.value" class="level-row" :class="level.value">
            <span class="level-dot"></span>
            <div><strong>{{ level.name }}</strong><small>{{ level.desc }}</small></div>
            <em>{{ level.localOnly ? '仅本地' : '可上云' }}</em>
          </div>
        </aside>
      </div>

      <section class="kb-policy-card">
        <div class="card-heading"><div><h2>知识库密级</h2></div></div>
        <el-table :data="kbs" row-key="id">
          <el-table-column label="知识库" min-width="260"><template #default="{ row }"><button type="button" class="kb-link" @click="router.push(`/knowledge/${row.id}`)"><el-icon><FolderOpened /></el-icon><span><strong>{{ row.name }}</strong><small>{{ row.description || '暂无描述' }}</small></span></button></template></el-table-column>
          <el-table-column label="文档数" width="100"><template #default="{ row }">{{ row.documentCount || 0 }}</template></el-table-column>
          <el-table-column label="密级" width="130"><template #default="{ row }"><span class="level-tag" :class="row.sensitivityLevel">{{ levelName(row.sensitivityLevel) }}</span></template></el-table-column>
          <el-table-column label="实际路由" width="140"><template #default="{ row }"><span class="route-badge" :class="{ local: isLocal(row.sensitivityLevel) }"><el-icon><Monitor v-if="isLocal(row.sensitivityLevel)" /><Connection v-else /></el-icon>{{ isLocal(row.sensitivityLevel) ? '本地模型' : (form.cloudEnabled ? '按云端策略' : '本地模型') }}</span></template></el-table-column>
          <el-table-column label="索引提醒" width="150"><template #default="{ row }"><span v-if="row.reindexRequired" class="warning-text"><el-icon><Warning /></el-icon>需要重建索引</span><span v-else class="muted">正常</span></template></el-table-column>
          <el-table-column label="操作" width="90" fixed="right"><template #default="{ row }"><el-button text type="primary" size="small" @click="router.push(`/knowledge/${row.id}`)">查看</el-button></template></el-table-column>
        </el-table>
      </section>
    </div>
  </AppShell>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { hybridApi, kbApi } from '../../api/knowledge'

const router = useRouter()
const config = ref(null)
const form = ref({
  cloudEnabled: true,
  cloudAllowedMaxLevel: 'INTERNAL',
  localChatModel: 'qwen2.5:3b',
  localChatBaseUrl: 'http://host.docker.internal:11434',
  localEmbeddingModel: 'qwen2.5:3b',
  localEmbeddingBaseUrl: 'http://host.docker.internal:11434',
  localEmbeddingRequired: false
})
const kbs = ref([])
const saving = ref(false)
const testing = ref(false)
const testResult = ref(null)
const levels = [
  { value: 'PUBLIC', name: 'PUBLIC · 公开', desc: '公开可发布的信息，云端允许时可走云端。', localOnly: false },
  { value: 'INTERNAL', name: 'INTERNAL · 内部', desc: '一般内部资料；云端允许上限为 INTERNAL 时才可使用云端。', localOnly: false },
  { value: 'SENSITIVE', name: 'SENSITIVE · 敏感', desc: '敏感内容强制本地检索与本地模型，不调用云端。', localOnly: true },
  { value: 'RESTRICTED', name: 'RESTRICTED · 机密', desc: '最高保密级别，强制本地处理且禁止静默降级。', localOnly: true }
]
const levelNames = { PUBLIC: '公开', INTERNAL: '内部', SENSITIVE: '敏感', RESTRICTED: '机密' }
const levelName = value => levelNames[value] || '内部'
const isLocal = value => ['SENSITIVE', 'RESTRICTED'].includes(value) || !form.value.cloudEnabled

const loadAll = async () => {
  const [cfgRes, kbRes] = await Promise.all([hybridApi.getConfig(), kbApi.list()])
  config.value = cfgRes.data
  form.value = {
    cloudEnabled: Boolean(config.value.cloudEnabled),
    cloudAllowedMaxLevel: config.value.cloudAllowedMaxLevel || 'INTERNAL',
    localChatModel: config.value.localChatModel || 'qwen2.5:3b',
    localChatBaseUrl: config.value.localChatBaseUrl || 'http://host.docker.internal:11434',
    localEmbeddingModel: config.value.localEmbeddingModel || 'qwen2.5:3b',
    localEmbeddingBaseUrl: config.value.localEmbeddingBaseUrl || config.value.localChatBaseUrl || 'http://host.docker.internal:11434',
    localEmbeddingRequired: Boolean(config.value.localEmbeddingRequired)
  }
  kbs.value = kbRes.data || []
}
onMounted(loadAll)

const save = async () => {
  saving.value = true
  try {
    const res = await hybridApi.updateConfig(form.value)
    config.value = res.data
    ElMessage.success('混合路由策略已保存，新问答会立即使用最新策略')
  } finally { saving.value = false }
}
const testLocal = async () => {
  testing.value = true
  testResult.value = null
  try {
    const res = await hybridApi.testLocal()
    testResult.value = res.data
  } finally { testing.value = false }
}
</script>

<style scoped>
.routing-page { max-width: 1430px; margin: 0 auto; padding: 32px 40px 50px; color: var(--smartdoc-text,#102a43); }
.page-heading { display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 19px; }.page-heading h1 { display: flex; align-items: center; gap: 11px; margin: 0; font-size: 28px; color: #102a43; }.page-heading h1 .el-icon { color: #3a546c; font-size: 29px; }.page-heading p { margin: 8px 0 0; color: #526a7e; font-size: 13px; }
.safety-banner { display: flex; align-items: flex-start; gap: 11px; padding: 13px 16px; margin-bottom: 20px; border: 1px solid #d7c7b9; border-radius: 12px; background: #f7eee5; color: #865f4d; }.safety-banner > .el-icon { margin-top: 2px; font-size: 19px; }.safety-banner strong { font-size: 13px; }.safety-banner p { margin: 4px 0 0; color: #9a7561; font-size: 12px; line-height: 1.6; }
.routing-layout { display: grid; grid-template-columns: minmax(0, 1.65fr) minmax(300px, .85fr); gap: 18px; margin-bottom: 20px; }.policy-card,.policy-explainer,.kb-policy-card { padding: 21px 22px; border: 1px solid #d5e8f2; border-radius: 15px; background: rgba(255, 255, 255, .72); }
.card-heading { display: flex; justify-content: space-between; gap: 15px; align-items: flex-start; margin-bottom: 16px; }.card-heading h2 { margin: 0; color: #1d3b55; font-size: 16px; }.card-heading p { margin: 5px 0 0; color: #8299ab; font-size: 12px; }.status-pill { padding: 5px 9px; border-radius: 7px; background: #e1f2fa; color: #3a546c; font-size: 11px; white-space: nowrap; }.status-pill.off { background: #f1ece4; color: #8c7b64; }
.form-row { display: flex; justify-content: space-between; align-items: center; gap: 18px; padding: 12px 14px; margin-bottom: 15px; border-radius: 10px; background: #e9f5fc; }.form-row strong,.form-row small { display: block; }.form-row strong { color: #3a546c; font-size: 13px; }.form-row small { margin-top: 4px; color: #8299ab; font-size: 11px; line-height: 1.5; }.form-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 13px; }.field-hint { display: block; margin-top: 5px; color: #8299ab; font-size: 11px; line-height: 1.5; }.test-row { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }.test-result { display: inline-flex; align-items: center; gap: 5px; color: #9b6e5d; font-size: 12px; }.test-result.ok { color: #3a546c; }.save-row { display: flex; justify-content: space-between; align-items: center; gap: 15px; margin-top: 19px; padding-top: 14px; border-top: 1px solid #e1f2fa; color: #8299ab; font-size: 11px; }
.policy-explainer h2 { margin: 0 0 16px; color: #1d3b55; font-size: 16px; }.level-row { display: flex; align-items: flex-start; gap: 9px; padding: 10px 0; border-bottom: 1px solid #e1f2fa; }.level-dot { width: 7px; height: 7px; margin-top: 5px; border-radius: 50%; background: #9eb6c7; flex: 0 0 7px; }.level-row.SENSITIVE .level-dot,.level-row.RESTRICTED .level-dot { background: #c58e78; }.level-row > div { flex: 1; min-width: 0; }.level-row strong,.level-row small { display: block; }.level-row strong { color: #3a546c; font-size: 12px; }.level-row small { margin-top: 3px; color: #8299ab; font-size: 11px; line-height: 1.5; }.level-row em { font-style: normal; color: #526a7e; font-size: 10px; white-space: nowrap; }.level-row.SENSITIVE em,.level-row.RESTRICTED em { color: #a06e5e; }.explainer-note { margin: 15px 0 0; color: #8299ab; font-size: 11px; line-height: 1.6; }
.kb-link { display: flex; align-items: center; gap: 9px; border: 0; background: transparent; color: #1d3b55; text-align: left; font: inherit; cursor: pointer; }.kb-link > .el-icon { color: #526a7e; font-size: 20px; }.kb-link strong,.kb-link small { display: block; }.kb-link strong { font-size: 13px; }.kb-link small { margin-top: 3px; color: #8299ab; font-size: 11px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 420px; }.level-tag { display: inline-block; padding: 4px 8px; border-radius: 6px; background: #e9f5fc; color: #3a546c; font-size: 11px; }.level-tag.SENSITIVE,.level-tag.RESTRICTED { background: #f4e9e3; color: #9c6b5b; }.route-badge { display: inline-flex; align-items: center; gap: 5px; color: #5f7c7d; font-size: 12px; }.route-badge.local { color: #9a6c57; }.warning-text { display: inline-flex; align-items: center; gap: 4px; color: #a47548; font-size: 12px; }.muted { color: #8299ab; font-size: 12px; }
@media(max-width:980px){.routing-layout{grid-template-columns:1fr}.routing-page{padding:22px 16px}.form-grid{grid-template-columns:1fr}.page-heading{flex-direction:column;gap:12px}}
</style>
