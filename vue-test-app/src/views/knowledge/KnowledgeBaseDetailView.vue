<template>
  <AppShell active="knowledge">
    <div class="kb-detail-page" v-loading="loading">
      <button type="button" class="back-link" @click="router.push('/knowledge')"><el-icon><ArrowLeft /></el-icon>返回知识库</button>
      <template v-if="kb">
        <header class="kb-detail-header">
          <div class="kb-title-block">
            <div class="kb-large-icon"><el-icon><FolderOpened /></el-icon></div>
            <div>
              <h1>{{ kb.name }}</h1>
              <p>{{ kb.description || '暂无描述' }}</p>
              <div class="kb-meta">
                <span class="meta-pill">{{ kb.visibility === 'ORGANIZATION' ? '所有登录用户可见' : '仅自己可见' }}</span>
                <span class="meta-pill" :class="kb.sensitivityLevel">{{ levelLabel(kb.sensitivityLevel) }}密级</span>
                <span class="meta-pill">{{ kb.reviewRequired ? '新文档需审核' : '默认自动发布' }}</span>
              </div>
            </div>
          </div>
          <div class="kb-header-actions">
            <el-button @click="askThisKb"><el-icon><ChatDotRound /></el-icon>向此知识库提问</el-button>
            <el-button @click="router.push({ path: '/governance', query: { kbId: kb.id } })"><el-icon><Stamp /></el-icon>文档治理</el-button>
            <el-button v-if="kb.canManage" @click="openSettings"><el-icon><Setting /></el-icon>设置</el-button>
            <el-button type="primary" :loading="uploading" @click="fileInputRef?.click()"><el-icon><Upload /></el-icon>上传文档</el-button>
            <input ref="fileInputRef" type="file" multiple class="hidden-input" accept=".pdf,.doc,.docx,.txt,.md,.ppt,.pptx,.xls,.xlsx,.jpg,.jpeg,.png,.gif,.webp" @change="onFilesSelected" />
          </div>
        </header>

        <el-alert v-if="kb.reindexRequired" type="warning" :closable="false" class="reindex-alert">
          <template #title>此知识库的密级在云端/本地路由之间发生了变化，请重建索引后再使用问答。</template>
          <el-button size="small" type="warning" plain :loading="reindexing" @click="reindexAll">重建全部索引</el-button>
        </el-alert>

        <section class="stats-strip">
          <div class="stat-box"><span>知识库文档</span><strong>{{ docs.length }}</strong><small>当前账号可访问</small></div>
          <div class="stat-box"><span>已建索引</span><strong>{{ indexedCount }}</strong><small>{{ stats.segmentCount || 0 }} 个分段</small></div>
          <div class="stat-box"><span>待审核</span><strong>{{ pendingCount }}</strong><small>草稿或审核中</small></div>
          <div class="stat-box"><span>可检索</span><strong>{{ retrievableCount }}</strong><small>已发布且在有效期</small></div>
        </section>

        <section class="doc-section">
          <div class="section-heading">
            <div><h2>知识库文档</h2><p>上传后的文档会按治理状态决定是否进入问答检索。</p></div>
            <el-button text @click="loadAll"><el-icon><Refresh /></el-icon>刷新</el-button>
          </div>
          <div v-if="!docs.length" class="doc-empty">
            <el-icon><DocumentAdd /></el-icon><h3>还没有文档</h3>
            <p>点击右上角“上传文档”，把第一份资料放进这个知识库。</p>
          </div>
          <el-table v-else :data="docs" row-key="id" class="doc-table">
            <el-table-column label="文档" min-width="280">
              <template #default="{ row }">
                <button type="button" class="doc-title-link" @click="openDoc(row)"><span class="doc-icon"><el-icon><Document /></el-icon></span><span><strong>{{ row.title || '未命名文档' }}</strong><small>{{ row.docNo || '—' }} · {{ row.docVersion || 'A/0' }}</small></span></button>
              </template>
            </el-table-column>
            <el-table-column label="治理状态" width="120">
              <template #default="{ row }"><span class="status-tag" :class="row.lifecycleStatus">{{ stateLabel(row.lifecycleStatus) }}</span></template>
            </el-table-column>
            <el-table-column label="可检索" width="100">
              <template #default="{ row }"><span class="retrieval-dot" :class="{ on: row.retrievable }">{{ row.retrievable ? '是' : '否' }}</span></template>
            </el-table-column>
            <el-table-column label="索引" width="100">
              <template #default="{ row }"><span class="retrieval-dot" :class="{ on: row.segments > 0 }">{{ row.segments > 0 ? `${row.segments} 段` : '未索引' }}</span></template>
            </el-table-column>
            <el-table-column label="更新时间" width="170">
              <template #default="{ row }">{{ formatTime(row.updateTime) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="170" fixed="right">
              <template #default="{ row }">
                <el-button text size="small" @click="openDoc(row)">查看</el-button>
                <el-button text size="small" :loading="indexingId === row.id" @click="reindexDoc(row)">重建索引</el-button>
              </template>
            </el-table-column>
          </el-table>
        </section>
      </template>
    </div>

    <el-dialog v-model="settingsVisible" title="知识库设置" width="540px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="名称" required><el-input v-model="settingsForm.name" maxlength="128" /></el-form-item>
        <el-form-item label="简介"><el-input v-model="settingsForm.description" type="textarea" :rows="3" maxlength="500" /></el-form-item>
        <div class="settings-grid">
          <el-form-item label="可见范围"><el-select v-model="settingsForm.visibility" style="width:100%"><el-option label="仅自己可见" value="PRIVATE" /><el-option label="所有登录用户可见" value="ORGANIZATION" /></el-select></el-form-item>
          <el-form-item label="密级"><el-select v-model="settingsForm.sensitivityLevel" style="width:100%"><el-option label="公开" value="PUBLIC" /><el-option label="内部" value="INTERNAL" /><el-option label="敏感（仅本地）" value="SENSITIVE" /><el-option label="机密（仅本地）" value="RESTRICTED" /></el-select></el-form-item>
        </div>
        <div class="setting-switch"><div><strong>新文档需要审核后发布</strong><small>开启：新文档进入草稿；关闭：自动发布。</small></div><el-switch v-model="settingsForm.reviewRequired" /></div>
        <el-alert v-if="settingsForm.sensitivityLevel !== kb?.sensitivityLevel" type="warning" :closable="false" title="修改密级后可能需要重新索引，尤其是云端/本地路由之间的切换。" />
      </el-form>
      <template #footer><el-button @click="settingsVisible = false">取消</el-button><el-button type="primary" :loading="savingSettings" @click="saveSettings">保存</el-button></template>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { kbApi } from '../../api/knowledge'
import { docApi } from '../../api/document'
import { fileApi } from '../../api/file'
import { aiApi } from '../../api/ai'

const route = useRoute()
const router = useRouter()
const kb = ref(null)
const docs = ref([])
const stats = ref({ documentCount: 0, segmentCount: 0 })
const loading = ref(false)
const uploading = ref(false)
const reindexing = ref(false)
const indexingId = ref('')
const fileInputRef = ref(null)
const settingsVisible = ref(false)
const savingSettings = ref(false)
const settingsForm = ref({ name: '', description: '', visibility: 'PRIVATE', sensitivityLevel: 'INTERNAL', reviewRequired: false })

const labels = { draft: '草稿', in_review: '待审核', published: '已发布', expired: '已过期', superseded: '已被替代', archived: '已归档' }
const levelMap = { PUBLIC: '公开', INTERNAL: '内部', SENSITIVE: '敏感', RESTRICTED: '机密' }
const stateLabel = value => labels[value] || value || '已发布'
const levelLabel = level => levelMap[level] || '内部'
const formatTime = value => value ? new Date(value).toLocaleString() : '—'
const indexedCount = computed(() => docs.value.filter(d => d.segments > 0).length)
const pendingCount = computed(() => docs.value.filter(d => ['draft', 'in_review'].includes(d.lifecycleStatus)).length)
const retrievableCount = computed(() => docs.value.filter(d => d.retrievable).length)

const loadAll = async () => {
  loading.value = true
  try {
    const [kbRes, docsRes] = await Promise.all([kbApi.get(route.params.id), kbApi.documents(route.params.id)])
    kb.value = kbRes.data
    docs.value = (docsRes.data || []).map(d => ({ ...d, segments: 0 }))
    const docStats = docs.value.map(async d => {
      try { const r = await aiApi.getDocumentSegments(d.id); d.segments = (r.data || []).length } catch (_) { d.segments = 0 }
    })
    const statsRequest = aiApi.getRagStatistics({ params: { knowledgeBaseId: route.params.id } }).catch(() => ({ data: null }))
    const [, statsRes] = await Promise.all([Promise.all(docStats), statsRequest])
    stats.value = statsRes?.data || { documentCount: indexedCount.value, segmentCount: 0 }
  } catch (e) {
    ElMessage.error(e?.message || '加载知识库失败')
  } finally { loading.value = false }
}
onMounted(loadAll)

const openDoc = row => router.push(`/editor/${row.id}`)
const askThisKb = () => {
  localStorage.setItem('smartdoc_last_kb', kb.value.id)
  router.push('/dashboard')
}

const reindexDoc = async row => {
  indexingId.value = row.id
  try {
    const detailRes = await docApi.getDocDetail(row.id)
    const content = detailRes?.data?.content || ''
    if (!content.trim()) { ElMessage.warning('这份文档还没有可索引的正文'); return }
    await aiApi.removeIndexedDocument(row.id).catch(() => {})
    await aiApi.indexWithSegment(row.id, content, 'AUTO')
    ElMessage.success('已提交重建索引任务')
  } finally { indexingId.value = '' }
}

const reindexAll = async () => {
  reindexing.value = true
  try {
    for (const d of docs.value) {
      await reindexDoc(d)
    }
    await kbApi.markReindexed(kb.value.id)
    kb.value.reindexRequired = false
    ElMessage.success('已提交全部索引重建任务')
  } finally { reindexing.value = false }
}

const onFilesSelected = async event => {
  const files = Array.from(event.target.files || [])
  event.target.value = ''
  if (!files.length) return
  uploading.value = true
  let success = 0
  const failed = []
  try {
    for (const rawFile of files) {
      try {
        const fileRes = await fileApi.upload(rawFile)
        const fileId = fileRes?.data?.fileId || fileRes?.data?.id
        if (!fileId) throw new Error('文件上传未返回 fileId')
        const docRes = await docApi.createDoc({ title: rawFile.name, fileId, knowledgeBaseId: route.params.id })
        const doc = docRes?.data
        const detail = doc?.id ? await docApi.getDocDetail(doc.id).catch(() => null) : null
        const content = detail?.data?.content || doc?.content || ''
        if (doc?.id && content.trim()) {
          await aiApi.indexWithSegment(doc.id, content, 'AUTO').catch(() => {})
        }
        success++
      } catch (e) { failed.push(rawFile.name) }
    }
    if (success) ElMessage.success(`已上传 ${success} 份文档${kb.value.reviewRequired ? '，请到文档治理提交审核' : ''}`)
    if (failed.length) ElMessage.error(`上传失败：${failed.slice(0, 3).join('、')}${failed.length > 3 ? '…' : ''}`)
    await loadAll()
  } finally { uploading.value = false }
}

const openSettings = () => {
  settingsForm.value = {
    name: kb.value.name || '', description: kb.value.description || '',
    visibility: kb.value.visibility || 'PRIVATE', sensitivityLevel: kb.value.sensitivityLevel || 'INTERNAL',
    reviewRequired: Boolean(kb.value.reviewRequired)
  }
  settingsVisible.value = true
}
const saveSettings = async () => {
  if (!settingsForm.value.name.trim()) { ElMessage.warning('请填写名称'); return }
  savingSettings.value = true
  try {
    await kbApi.update(kb.value.id, settingsForm.value)
    ElMessage.success('知识库设置已保存')
    settingsVisible.value = false
    await loadAll()
  } finally { savingSettings.value = false }
}
</script>

<style scoped>
.kb-detail-page { max-width: 1400px; margin: 0 auto; padding: 30px 40px 50px; color: var(--smartdoc-text,#344038); }
.back-link { display: inline-flex; align-items: center; gap: 5px; margin-bottom: 18px; border: 0; background: transparent; color: #839085; font: inherit; font-size: 13px; cursor: pointer; }
.back-link:hover { color: #4f6855; }
.kb-detail-header { display: flex; flex-wrap: wrap; align-items: flex-start; justify-content: space-between; gap: 20px; margin-bottom: 25px; }
.kb-title-block { display: flex; align-items: flex-start; gap: 15px; min-width: 360px; max-width: 760px; }
.kb-large-icon { width: 52px; height: 52px; flex: 0 0 52px; display: grid; place-items: center; border-radius: 15px; background: #eaf2e5; color: #55705a; font-size: 27px; }
.kb-title-block h1 { margin: 0; color: #344039; font-size: 25px; }.kb-title-block p { margin: 7px 0 10px; color: #88948a; font-size: 13px; line-height: 1.5; }
.kb-meta { display: flex; flex-wrap: wrap; gap: 7px; }.meta-pill { padding: 4px 8px; border-radius: 6px; background: #eef3ea; color: #6b806c; font-size: 11px; }.meta-pill.SENSITIVE,.meta-pill.RESTRICTED { background: #f5e9e4; color: #9a6657; }
.kb-header-actions { display: flex; flex-wrap: wrap; gap: 8px; justify-content: flex-end; }
.hidden-input { display: none; }
.reindex-alert { margin-bottom: 18px; }
.stats-strip { display: grid; grid-template-columns: repeat(4, 1fr); gap: 13px; margin-bottom: 28px; }
.stat-box { padding: 17px 18px; border: 1px solid #dbe3d7; border-radius: 13px; background: rgba(255,253,249,.65); }.stat-box span,.stat-box small { display: block; color: #8b998b; font-size: 12px; }.stat-box strong { display: block; margin: 8px 0 4px; color: #405744; font-size: 25px; }.stat-box small { font-size: 11px; color: #a0aa9e; }
.doc-section { padding: 22px 24px 16px; border: 1px solid #dbe3d7; border-radius: 15px; background: rgba(255,253,249,.7); }
.section-heading { display: flex; align-items: flex-start; justify-content: space-between; margin-bottom: 15px; }.section-heading h2 { margin: 0; color: #3e5043; font-size: 16px; }.section-heading p { margin: 5px 0 0; color: #92a093; font-size: 12px; }
.doc-empty { padding: 55px 20px; text-align: center; color: #8e9b90; }.doc-empty > .el-icon { font-size: 38px; }.doc-empty h3 { margin: 10px 0 5px; color: #5c6e5f; }.doc-empty p { margin: 0; font-size: 13px; }
.doc-title-link { display: flex; align-items: center; gap: 10px; border: 0; background: transparent; color: inherit; text-align: left; font: inherit; cursor: pointer; }.doc-title-link:hover strong { color: #4f7157; }.doc-icon { width: 30px; height: 30px; display: grid; place-items: center; border-radius: 8px; background: #eef3e9; color: #6b826b; }.doc-title-link strong,.doc-title-link small { display: block; }.doc-title-link strong { color: #46564a; font-size: 13px; }.doc-title-link small { margin-top: 3px; color: #99a398; font-size: 11px; }
.status-tag { display: inline-block; padding: 4px 8px; border-radius: 6px; background: #eef3ea; color: #627a64; font-size: 11px; }.status-tag.draft { background: #f3f0e9; color: #8e8063; }.status-tag.in_review { background: #f6eddc; color: #9a7740; }.status-tag.expired,.status-tag.superseded,.status-tag.archived { background: #f1e9e8; color: #98706c; }
.retrieval-dot { color: #9a958e; font-size: 12px; }.retrieval-dot.on { color: #5f7c62; }
.settings-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 13px; }.setting-switch { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 12px 14px; margin-bottom: 14px; border-radius: 10px; background: #f6f5ee; }.setting-switch strong,.setting-switch small { display: block; }.setting-switch strong { color: #526457; font-size: 13px; }.setting-switch small { margin-top: 4px; color: #8e9b91; font-size: 11px; }
@media(max-width:900px){.kb-detail-page{padding:24px 18px}.stats-strip{grid-template-columns:repeat(2,1fr)}.kb-detail-header{flex-direction:column}.kb-header-actions{justify-content:flex-start}}@media(max-width:600px){.stats-strip{grid-template-columns:1fr}.settings-grid{grid-template-columns:1fr}}
</style>
