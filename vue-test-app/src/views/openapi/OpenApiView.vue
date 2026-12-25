<template>
  <AppShell active="openapi">
    <div class="oa-page">
      <header class="page-heading">
        <div>
          <h1><el-icon><Key /></el-icon>Open API 数据中台</h1>
        </div>
        <div class="heading-actions">
          <el-button @click="openSpec">查看 OpenAPI 3.0.3 规范</el-button>
          <el-button type="primary" @click="createVisible = true"><el-icon><Plus /></el-icon>新建 API Key</el-button>
        </div>
      </header>

      <section class="panel">
        <div class="panel-heading"><div><h2>已签发 API Key 台账</h2></div><el-button text @click="loadAll">刷新</el-button></div>
        <el-table :data="keys" size="small" empty-text="暂无 API Key，点击右上角创建面向外部系统的受控密钥">
          <el-table-column prop="name" label="名称" min-width="150" />
          <el-table-column prop="keyPrefix" label="密钥前缀" width="150" />
          <el-table-column label="能力位" min-width="200">
            <template #default="{ row }">
              <el-tag v-for="s in row.scopes || []" :key="s" size="small" style="margin-right:4px">{{ s }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="授权知识库" min-width="140">
            <template #default="{ row }">{{ (row.allowedKbIds || []).includes('*') ? '全部知识库' : (row.allowedKbIds || []).join(', ') }}</template>
          </el-table-column>
          <el-table-column prop="rateLimitRpm" label="限流(RPM)" width="95" />
          <el-table-column label="状态" width="80"><template #default="{ row }"><el-tag size="small" :type="row.status === 1 ? 'success' : 'danger'">{{ row.status === 1 ? '生效' : '已吊销' }}</el-tag></template></el-table-column>
          <el-table-column label="最近调用" width="160"><template #default="{ row }">{{ row.lastUsedAt ? new Date(row.lastUsedAt).toLocaleString() : '从未调用' }}</template></el-table-column>
          <el-table-column label="操作" width="130" fixed="right">
            <template #default="{ row }">
              <el-button v-if="row.status === 1" text type="warning" size="small" @click="revoke(row)">吊销</el-button>
              <el-button text type="danger" size="small" @click="remove(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </section>

      <section class="panel" style="margin-top:16px;">
        <div class="panel-heading"><div><h2>快速对接示例（cURL）</h2></div></div>
        <pre class="code-box">{{ curlExample }}</pre>
      </section>
    </div>

    <el-dialog v-model="createVisible" title="新建 Open API Key" width="520px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="接入系统 / 密钥名称" required><el-input v-model="form.name" placeholder="例如 ERP 采购助手 / OA 审批机器人" /></el-form-item>
        <el-form-item label="授权能力位（最小权限原则）">
          <el-checkbox-group v-model="form.scopes">
            <el-checkbox label="retrieve">retrieve（知识片段检索）</el-checkbox>
            <el-checkbox label="chat">chat（混合路由问答）</el-checkbox>
            <el-checkbox label="ingest">ingest（幂等文档写入）</el-checkbox>
            <el-checkbox label="impersonate">impersonate（X-Acting-User-ID 透传）</el-checkbox>
          </el-checkbox-group>
        </el-form-item>
        <el-form-item label="允许访问的知识库（留空表示全部）">
          <el-select v-model="form.allowedKbIds" multiple filterable placeholder="留空表示全部知识库" style="width:100%">
            <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
          </el-select>
        </el-form-item>
        <div class="two-col">
          <el-form-item label="每分钟限流（RPM）"><el-input-number v-model="form.rateLimitRpm" :min="1" :max="6000" style="width:100%" /></el-form-item>
          <el-form-item label="有效天数（留空永久）"><el-input-number v-model="form.expiresDays" :min="1" :max="3650" style="width:100%" /></el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="createKey">生成密钥</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="createdVisible" title="API Key 已创建（请立即复制保存）" width="520px">
      <el-alert type="warning" :closable="false" title="出于安全考虑，明文 API Key 仅展示一次，关闭弹窗后将无法再次查看。" style="margin-bottom:12px;" />
      <el-input :model-value="createdKey" readonly>
        <template #append><el-button @click="copyKey">复制</el-button></template>
      </el-input>
    </el-dialog>

    <el-dialog v-model="specVisible" title="OpenAPI 3.0.3 规范" width="680px">
      <pre class="code-box">{{ specJson }}</pre>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { openApiKeyApi } from '../../api/wecom'
import { kbApi } from '../../api/knowledge'

const keys = ref([])
const kbs = ref([])
const createVisible = ref(false)
const creating = ref(false)
const createdVisible = ref(false)
const createdKey = ref('')
const specVisible = ref(false)
const specJson = ref('')
const form = ref({ name: '', scopes: ['retrieve', 'chat', 'impersonate'], allowedKbIds: [], rateLimitRpm: 60, expiresDays: 90 })

const curlExample = computed(() => `curl -X POST "${window.location.origin}/api/open/v1/chat" \\
  -H "Content-Type: application/json" \\
  -H "X-API-Key: sk-sd-你的密钥" \\
  -H "X-Acting-User-ID: zhangsan" \\
  -d '{"knowledgeBaseId":"default","question":"出差住宿报销标准是什么？"}'`)

const loadAll = async () => {
  const [kRes, kbRes] = await Promise.all([openApiKeyApi.list(), kbApi.list().catch(() => ({ data: [] }))])
  keys.value = kRes.data || []
  kbs.value = kbRes.data || []
}
onMounted(loadAll)

const createKey = async () => {
  if (!form.value.name.trim()) return ElMessage.warning('请填写密钥名称')
  creating.value = true
  try {
    const payload = {
      name: form.value.name.trim(),
      scopes: form.value.scopes,
      allowedKbIds: form.value.allowedKbIds.length ? form.value.allowedKbIds : ['*'],
      rateLimitRpm: form.value.rateLimitRpm,
      expiresDays: form.value.expiresDays
    }
    const res = await openApiKeyApi.create(payload)
    createdKey.value = res.data?.apiKey || ''
    createVisible.value = false
    createdVisible.value = true
    form.value.name = ''
    await loadAll()
  } finally { creating.value = false }
}

const copyKey = async () => {
  try { await navigator.clipboard.writeText(createdKey.value); ElMessage.success('已复制到剪贴板') }
  catch (_) { ElMessage.info('请手动选中复制') }
}

const revoke = async row => {
  await openApiKeyApi.revoke(row.id)
  ElMessage.success('API Key 已吊销')
  await loadAll()
}

const remove = async row => {
  await openApiKeyApi.remove(row.id)
  ElMessage.success('API Key 已删除')
  await loadAll()
}

const openSpec = async () => {
  const res = await openApiKeyApi.spec()
  specJson.value = JSON.stringify(res, null, 2)
  specVisible.value = true
}
</script>

<style scoped>
.oa-page { max-width: 1440px; margin: 0 auto; padding: 30px 40px 50px; color: var(--smartdoc-text, #102a43); }
.page-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 18px; }
.page-heading h1 { display: flex; align-items: center; gap: 10px; margin: 0; font-size: 26px; color: #102a43; }
.page-heading p { margin: 7px 0 0; color: #526a7e; font-size: 13px; }
.heading-actions { display: flex; gap: 8px; }
.panel { padding: 20px 22px; border: 1px solid #d5e8f2; border-radius: 15px; background: rgba(255, 255, 255, .76); }
.panel-heading { display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 14px; }
.panel-heading h2 { margin: 0; color: #1d3b55; font-size: 16px; }
.panel-heading p { margin: 4px 0 0; color: #8299ab; font-size: 12px; }
.two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.code-box { margin: 0; padding: 14px 16px; border-radius: 10px; background: #102a43; color: #e1f2fa; font-size: 12px; line-height: 1.65; overflow-x: auto; max-height: 420px; }
</style>
