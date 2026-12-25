<template>
  <AppShell active="toolbox">
  <div class="toolbox-page" v-loading="pageLoading">
    <header class="toolbox-header">
      <div>
        <div class="title-row"><button type="button" class="title-mark title-mark--btn" title="返回知识助手首页" @click="goHome"><img src="/smartdoc-icon.png" alt="SmartDoc" class="title-mark-img" /></button><div><h1>文档处理工具箱</h1></div></div>
      </div>
      <div class="header-actions">
        <el-button plain @click="scrollToProductivity"><el-icon><Grid /></el-icon> 生产力中心</el-button><el-button plain @click="fetchDocuments"><el-icon><Refresh /></el-icon> 刷新文档</el-button>
        <el-button type="primary" @click="router.push('/editor/chat-mode')"><el-icon><ChatDotRound /></el-icon> 企业知识库问答</el-button>
      </div>
    </header>

    <section class="workspace-grid">
      <aside class="document-pane">
        <div class="pane-heading"><div><h3>当前文档</h3></div><el-button text @click="clearSelection" v-if="selectedDocumentId">清除</el-button></div>
        <div class="doc-selector-stack">
          <div class="selector-field">
            <label class="selector-label">所属知识库</label>
            <el-select v-model="selectedKbId" filterable placeholder="选择知识库" class="document-select" @change="onKbChange">
              <el-option value="ALL" label="全部知识库">
                <div class="option-row"><span>全部知识库</span><small>{{ documents.length }} 份</small></div>
              </el-option>
              <el-option v-for="kb in knowledgeBases" :key="kb.id" :label="kb.name" :value="String(kb.id)">
                <div class="option-row"><span>{{ kb.name }}</span><small>{{ kbDocCounts[String(kb.id)] || 0 }} 份</small></div>
              </el-option>
            </el-select>
          </div>
          <div class="selector-field">
            <label class="selector-label">
              <span>选择文档</span>
              <span class="selector-count">共 {{ filteredDocuments.length }} 份</span>
            </label>
            <el-select
              v-model="selectedDocumentId"
              filterable
              clearable
              :placeholder="filteredDocuments.length ? (selectedKbId === 'ALL' ? '选择已有文档（支持搜索）' : `选择「${selectedKbName}」中的文档`) : '该知识库下暂无文档'"
              :no-data-text="selectedKbId === 'ALL' ? '暂无可选文档' : '该知识库下暂无文档'"
              class="document-select"
              @change="loadSelectedDocument"
              @clear="clearSelection"
            >
              <el-option v-for="doc in filteredDocuments" :key="doc.id" :label="doc.title || doc.name || '未命名文档'" :value="String(doc.id)">
                <div class="option-row">
                  <span>{{ doc.title || doc.name || '未命名文档' }}</span>
                  <small>{{ selectedKbId === 'ALL' ? `${kbNameOf(doc)} · ${formatDate(doc.updateTime || doc.createdAt)}` : formatDate(doc.updateTime || doc.createdAt) }}</small>
                </div>
              </el-option>
            </el-select>
          </div>
        </div>
        <div class="doc-preview" :class="{ empty: !workingContent }">
          <template v-if="workingContent"><div class="preview-label">可处理文本</div><p>{{ workingContent }}</p></template>
          <template v-else><el-icon :size="28"><Document /></el-icon><strong>尚未选择可编辑文档</strong><span>可选择文档，或直接粘贴文本开始处理。</span></template>
        </div>
        <el-input v-model="workingContent" type="textarea" :rows="9" resize="none" placeholder="在这里粘贴或编辑待处理的文本…" class="content-input" />
        <div class="document-actions"><el-button @click="loadSelectedDocument" :disabled="!selectedDocumentId">重新读取</el-button><el-button type="primary" :loading="saving" @click="saveToDocument" :disabled="!selectedDocumentId || !workingContent"><el-icon><FolderChecked /></el-icon> 保存为新版本</el-button></div>
      </aside>

      <main class="tools-pane">
        <div class="pane-heading"><div><h3>工具矩阵</h3></div><span class="selection-hint">{{ selectedTool ? selectedTool.name : '请选择一个工具' }}</span></div>
        <div class="tool-groups">
          <section v-for="group in toolGroups" :key="group.name" class="tool-group"><div class="group-label"><span :style="{ background: group.color }"></span>{{ group.name }}</div><div class="tool-card-grid"><button v-for="tool in group.items" :key="tool.id" class="tool-card" :class="{ active: activeToolId === tool.id, 'is-planned': tool.mode === 'planned' }" :disabled="tool.mode === 'planned'" @click="selectTool(tool)"><span class="tool-icon" :style="tool.mode === 'planned' ? undefined : { background: tool.tint, color: tool.color }"><el-icon><component :is="tool.icon" /></el-icon></span><span class="tool-card-copy"><strong>{{ tool.name }}</strong><small>{{ tool.mode === 'planned' ? '功能优化中，敬请期待' : tool.description }}</small></span><el-icon class="tool-arrow"><ArrowRight /></el-icon><em v-if="tool.mode === 'planned'">优化中</em></button></div></section>
        </div>
      </main>

      <aside class="operation-pane">
        <div class="pane-heading"><div><h3>{{ selectedTool?.name || '选择工具' }}</h3></div></div>
        <template v-if="selectedTool">
          <div v-if="selectedTool.mode === 'planned'" class="planned-state"><span class="planned-icon"><el-icon><Timer /></el-icon></span><strong>功能优化中，敬请期待</strong><p>{{ selectedTool.name }} 正在完善中，开放后会在这里提供完整的配置与执行入口。</p></div>
          <div v-else-if="selectedTool.id === 'format'" class="setting-block"><label>排版预设</label><el-radio-group v-model="formatPreset" class="preset-group"><el-radio-button label="formal">正式报告</el-radio-button><el-radio-button label="clear">清晰阅读</el-radio-button><el-radio-button label="compact">紧凑笔记</el-radio-button></el-radio-group></div>
          <div v-else-if="selectedTool.id === 'compare'" class="setting-block"><label>对比对象</label><el-select v-model="compareDocumentId" filterable placeholder="选择第二份文档" class="document-select"><el-option-group v-for="group in groupedCompareCandidates" :key="group.kbId" :label="group.kbName"><el-option v-for="doc in group.docs" :key="doc.id" :label="doc.title || doc.name" :value="String(doc.id)" /></el-option-group></el-select></div>
          <div v-else-if="selectedTool.id === 'pdf'" class="setting-block">
            <label>PDF 操作</label>
            <el-radio-group v-model="pdfOperation" class="preset-group"><el-radio-button label="split">拆分页面</el-radio-button><el-radio-button label="merge">合并两份 PDF</el-radio-button></el-radio-group>
            <div class="quick-upload-row">
              <input ref="toolFileInput" class="hidden-file-input" type="file" accept=".pdf" @change="onQuickToolFileSelected" />
              <el-button size="small" plain :loading="quickUploading" @click="toolFileInput?.click()"><el-icon><UploadFilled /></el-icon> 上传本地 PDF</el-button>
              <small>{{ selectedDocumentId ? `已选：${documentTitle(activeDocument)}` : '可从左侧选择或直接上传 PDF' }}</small>
            </div>
            <template v-if="pdfOperation === 'split'"><el-input v-model="pdfPages" class="page-input" placeholder="页码，例如 1-3,5；留空则导出全部页" /></template>
            <template v-else><el-select v-model="compareDocumentId" filterable placeholder="选择第二份 PDF 文档" class="document-select"><el-option-group v-for="group in groupedCompareCandidates" :key="group.kbId" :label="group.kbName"><el-option v-for="doc in group.docs" :key="doc.id" :label="doc.title || doc.name" :value="String(doc.id)" /></el-option-group></el-select></template>
          </div>
          <div v-else-if="selectedTool.id === 'ocr'" class="setting-block">
            <label>OCR 识别文件</label>
            <div class="quick-upload-row">
              <input ref="toolFileInput" class="hidden-file-input" type="file" accept=".png,.jpg,.jpeg,.bmp,.webp,.tif,.tiff,.pdf" @change="onQuickToolFileSelected" />
              <el-button size="small" plain :loading="quickUploading" @click="toolFileInput?.click()"><el-icon><UploadFilled /></el-icon> 上传图片或扫描 PDF</el-button>
              <small>{{ selectedDocumentId ? `已选：${documentTitle(activeDocument)}` : '请上传或从左侧选择图片/扫描 PDF' }}</small>
            </div>
          </div>
          <div v-else-if="selectedTool.id === 'table'" class="setting-block">
            <label>Word 表格源文件</label>
            <div class="quick-upload-row">
              <input ref="toolFileInput" class="hidden-file-input" type="file" accept=".docx" @change="onQuickToolFileSelected" />
              <el-button size="small" plain :loading="quickUploading" @click="toolFileInput?.click()"><el-icon><UploadFilled /></el-icon> 上传 Word (.docx)</el-button>
              <small>{{ selectedDocumentId ? `已选：${documentTitle(activeDocument)}` : '请上传或从左侧选择含表格的 DOCX' }}</small>
            </div>
          </div>
          <div v-else-if="selectedTool.id === 'convert'" class="setting-block"><label>导出格式</label><el-radio-group v-model="exportFormat" class="preset-group"><el-radio-button label="txt">TXT</el-radio-button><el-radio-button label="md">Markdown</el-radio-button><el-radio-button label="pdf">PDF</el-radio-button><el-radio-button label="docx">Word</el-radio-button></el-radio-group></div>
          <div v-else-if="selectedTool.id === 'translate'" class="setting-block translate-settings">
            <label>翻译语言</label>
            <div class="language-row"><el-select v-model="sourceLanguage" placeholder="源语言"><el-option v-for="language in sourceLanguages" :key="language.value" :label="language.label" :value="language.value" /></el-select><el-icon class="language-arrow"><Right /></el-icon><el-select v-model="targetLanguage" placeholder="目标语言"><el-option v-for="language in targetLanguages" :key="language.value" :label="language.label" :value="language.value" /></el-select></div>
            <label>译文风格</label><el-radio-group v-model="translationStyle" class="preset-group"><el-radio-button label="faithful">忠实准确</el-radio-button><el-radio-button label="natural">自然流畅</el-radio-button><el-radio-button label="formal">正式专业</el-radio-button></el-radio-group>
          </div>
          <div v-else-if="selectedTool.id === 'ppt'" class="setting-block"><label>PPT 主题</label><el-select v-model="pptTheme" class="document-select"><el-option label="莫兰迪浅色" value="morandi" /><el-option label="商务蓝" value="business" /><el-option label="极简白" value="minimal" /></el-select></div>
          <div v-else class="setting-block"><label>处理范围</label><div class="scope-card"><el-icon><DocumentChecked /></el-icon><span>{{ selectedDocumentId ? '当前选中文档（可保存为新版本）' : '当前文本草稿（不会自动覆盖文档）' }}</span></div></div>
          <el-button class="run-button" type="primary" :loading="running" :disabled="selectedTool.mode === 'planned' || (!workingContent && !['ocr', 'pdf', 'table', 'convert'].includes(selectedTool.id))" @click="runTool"><el-icon><MagicStick /></el-icon>{{ selectedTool.mode === 'planned' ? '功能优化中，敬请期待' : `执行${selectedTool.name}` }}</el-button>
          <ToolTaskStatus :visible="taskState.visible" :status="taskState.status" :progress="taskState.progress" :message="taskState.message" @retry="runTool" @dismiss="taskState.visible = false" />
        </template>
        <div v-else class="empty-operation"><el-icon :size="32"><Operation /></el-icon><p>从中间选择一个工具开始。</p></div>
        <div class="result-panel" v-if="result"><div class="result-heading"><span>处理结果</span><el-button text size="small" @click="result = ''">清除</el-button></div><pre>{{ result }}</pre><div class="result-actions"><el-button size="small" @click="copyResult">复制结果</el-button><el-button v-if="resultCanApply" size="small" type="primary" @click="applyResult">应用到编辑区</el-button></div></div>
      </aside>
    </section>

    <div ref="productivityRef">
    <AdvancedWorkspace :current-content="workingContent" :current-document="activeDocument" :available-documents="documents" :knowledge-bases="knowledgeBases" @apply="value => workingContent = value" />
    </div>
  </div>
  </AppShell>
</template>

<script setup>
import AppShell from '../../components/layout/AppShell.vue'
import { computed, nextTick, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { docApi } from '../../api/document'
import { aiApi } from '../../api/ai'
import { fileApi } from '../../api/file'
import { kbApi } from '../../api/knowledge'
import AdvancedWorkspace from './AdvancedWorkspace.vue'
import ToolTaskStatus from '../../components/toolbox/ToolTaskStatus.vue'

const router = useRouter()
const route = useRoute()
const goHome = () => {
  localStorage.removeItem('smartdoc_active_conversation')
  router.push('/dashboard')
}
const pageLoading = ref(false)
const saving = ref(false)
const running = ref(false)
const taskState = ref({ visible: false, status: 'running', progress: 0, message: '' })
const documents = ref([])
const knowledgeBases = ref([])
const selectedKbId = ref('ALL')
const selectedDocumentId = ref('')
const compareDocumentId = ref('')
const workingContent = ref('')
const activeToolId = ref('clean')
const formatPreset = ref('formal')
const exportFormat = ref('txt')
const sourceLanguage = ref('auto')
const targetLanguage = ref('en')
const translationStyle = ref('faithful')
const pdfOperation = ref('split')
const pdfPages = ref('')
const toolFileInput = ref(null)
const quickUploading = ref(false)
const pptTheme = ref('morandi')
const result = ref('')
const resultCanApply = ref(false)
const operationCount = ref(Number(localStorage.getItem('smartdoc_toolbox_operations') || 0))
const productivityRef = ref(null)

const toolGroups = [
  { name: '内容优化', color: '#ACA0CE', items: [
    { id: 'format', name: '智能排版', description: '统一标题与段落', detail: '为正文套用更整洁的排版结构，适合报告、方案和会议纪要。', tip: '处理结果可先预览，再保存为文档新版本。', icon: 'Brush', color: '#7B6A9C', tint: '#EEEAF6' },
    { id: 'clean', name: '文本清洗', description: '空行、空格与重复段落', detail: '自动清理多余空白、重复段落和常见全半角问题，让文本回到清爽状态。', tip: '清洗规则只处理格式噪音，不会主动改写内容。', icon: 'Delete', color: '#0e74b8', tint: '#e9f5fc' },
    { id: 'proofread', name: 'AI 校对', description: '错别字、语病与标点', detail: '使用当前配置的大模型给出校对后的文本，并保持原意和语气。', tip: '建议先阅读 AI 结果，再应用到编辑区。', icon: 'CircleCheck', color: '#B87869', tint: '#F8E9E4' },
    { id: 'compare', name: '文档对比', description: '查看两份文档差异', detail: '按段落标出新增和删除内容，同时统计两份文档的相似部分。', tip: '需要先选择当前文档或粘贴文本，再选择第二份文档。', icon: 'Connection', color: '#6585A8', tint: '#E7EEF7' }
  ]},
  { name: 'AI 生成', color: '#DFCED6', items: [
    { id: 'summary', name: '智能摘要', description: '提炼核心结论', detail: '基于正文生成短摘要，适合快速浏览和对外同步。', tip: '摘要会显示在结果区，可复制或应用到编辑区。', icon: 'DocumentCopy', color: '#A16F87', tint: '#F7E9EF' },
    { id: 'keywords', name: '关键词提取', description: '识别主题标签', detail: '从正文提取最关键的主题词，可直接用于文档标签或汇报标题。', tip: '默认生成 8 个关键词。', icon: 'CollectionTag', color: '#A16F87', tint: '#F7E9EF' },
    { id: 'ppt', name: '一键生成 PPT', description: '生成可预览演示稿', detail: '调用平台现有 PPT Skill，为文档生成可直接预览的 HTML 演示稿。', tip: '生成后将在新页面打开演示稿预览。', icon: 'Monitor', color: '#A16F87', tint: '#F7E9EF' },
    { id: 'mindmap', name: '思维导图', description: 'DeepSeek 结构化导图', detail: '通过 DeepSeek 提炼内容层级并生成 Mermaid 思维导图。', tip: '结果可直接复制到支持 Mermaid 的 Markdown 文档。', icon: 'Share', color: '#A16F87', tint: '#F7E9EF' },
    { id: 'translate', name: '多语文档翻译', description: 'PDF / Word / TXT 多语言互译', detail: '读取文档已提取的正文，通过 DeepSeek 生成自然、完整的多语言译文。', tip: '可选择源语言、目标语言和译文风格；译文可复制或应用到编辑区。', icon: 'Connection', color: '#A16F87', tint: '#F7E9EF' }
  ]},
  { name: '安全与交付', color: '#e9f5fc', items: [
    { id: 'mask', name: '敏感信息脱敏', description: '手机号、邮箱、身份证', detail: '在浏览器本地对常见手机号、邮箱和身份证号进行掩码处理，便于安全分享。', tip: '仅处理常见规则，不代替企业级数据安全审查。', icon: 'Lock', color: '#0e74b8', tint: '#e9f5fc' },
    { id: 'convert', name: '格式导出', description: 'TXT / Markdown / PDF / Word', detail: '支持将任意文档或编辑区正文导出为 TXT、Markdown、PDF 或 Word (.docx) 文件。', tip: '支持所有在线文档与粘贴正文直接导出，原始 DOCX/PDF 会优先保留源文件转换。', icon: 'Download', color: '#0e74b8', tint: '#e9f5fc' },
    { id: 'pdf', name: 'PDF 工具', description: '拆分、合并与提取页面', detail: '选择页码可拆分 PDF；另选一份文档则合并两份 PDF。', tip: '任务由 RabbitMQ 异步执行，完成后直接下载。', icon: 'Files', color: '#0e74b8', tint: '#e9f5fc' },
    { id: 'ocr', name: 'OCR 识别', description: '图片转可编辑文本', detail: '识别已上传图片中的中英文文字，并生成 TXT 结果。', tip: '任务完成后可下载识别文本。', icon: 'Picture', color: '#0e74b8', tint: '#e9f5fc' },
    { id: 'table', name: '表格提取', description: 'Word 表格导出 Excel', detail: '提取 DOCX 文档内的表格，生成可编辑 Excel 文件。', tip: '任务完成后可下载 XLSX 文件。', icon: 'Grid', color: '#0e74b8', tint: '#e9f5fc' }
  ]}
]

const selectedTool = computed(() => toolGroups.flatMap(group => group.items).find(tool => tool.id === activeToolId.value))
const availableToolCount = computed(() => toolGroups.flatMap(group => group.items).filter(tool => tool.mode !== 'planned').length)
const docKbId = (doc) => String(doc?.knowledgeBaseId || 'default')
const kbNameMap = computed(() => {
  const map = new Map()
  for (const kb of knowledgeBases.value) {
    if (kb?.id != null) map.set(String(kb.id), kb.name || '未命名知识库')
  }
  return map
})
const kbNameOf = (doc) => {
  const id = docKbId(doc)
  return kbNameMap.value.get(id) || (id === 'default' ? '默认知识库' : '未分类知识库')
}
const kbDocCounts = computed(() => {
  const counts = {}
  for (const doc of documents.value) {
    const id = docKbId(doc)
    counts[id] = (counts[id] || 0) + 1
  }
  return counts
})
const filteredDocuments = computed(() => {
  if (selectedKbId.value === 'ALL') return documents.value
  return documents.value.filter(doc => docKbId(doc) === selectedKbId.value)
})
const selectedKbName = computed(() => {
  if (selectedKbId.value === 'ALL') return '全部知识库'
  return kbNameMap.value.get(selectedKbId.value) || (selectedKbId.value === 'default' ? '默认知识库' : '当前知识库')
})
const activeDocument = computed(() => documents.value.find(doc => String(doc.id) === selectedDocumentId.value) || null)
const compareCandidates = computed(() => documents.value.filter(doc => String(doc.id) !== selectedDocumentId.value))
const groupedCompareCandidates = computed(() => {
  const buckets = new Map()
  for (const doc of compareCandidates.value) {
    const id = docKbId(doc)
    if (!buckets.has(id)) {
      buckets.set(id, { kbId: id, kbName: kbNameOf(doc), docs: [] })
    }
    buckets.get(id).docs.push(doc)
  }
  const ordered = []
  for (const kb of knowledgeBases.value) {
    const id = String(kb.id)
    if (buckets.has(id)) {
      ordered.push(buckets.get(id))
      buckets.delete(id)
    }
  }
  for (const group of buckets.values()) ordered.push(group)
  return ordered
})
const completedCount = computed(() => operationCount.value)
const selectTool = tool => {
  if (tool.mode === 'planned') return
  activeToolId.value = tool.id
}
const sourceLanguages = [
  { value: 'auto', label: '自动识别' }, { value: 'zh', label: '中文' }, { value: 'en', label: '英语' }, { value: 'ja', label: '日语' }, { value: 'ko', label: '韩语' }, { value: 'fr', label: '法语' }, { value: 'de', label: '德语' }, { value: 'es', label: '西班牙语' }, { value: 'ru', label: '俄语' }, { value: 'ar', label: '阿拉伯语' }
]
const targetLanguages = sourceLanguages.filter(language => language.value !== 'auto')
const languageName = (value) => sourceLanguages.find(language => language.value === value)?.label || value
const sourceLanguageName = () => sourceLanguage.value === 'auto' ? '自动识别的源语言' : languageName(sourceLanguage.value)

function scrollToProductivity() { productivityRef.value?.scrollIntoView({ behavior: 'smooth', block: 'start' }) }
function keywordText(value) {
  if (value && typeof value === 'object') {
    return String(value.word ?? value.keyword ?? value.name ?? '').trim()
  }
  const raw = String(value ?? '').trim()
  const jsonMatch = raw.match(/"(?:word|keyword)"\s*:\s*"([^"]+)"/i)
  return (jsonMatch?.[1] || raw)
    .replace(/^\s*(?:[-*•]|\d+[.、)、])\s*/, '')
    .replace(/^[\[\]{}`'"]+|[\[\]{}`'"]+$/g, '')
    .trim()
}

function keywordList(data) {
  const values = Array.isArray(data)
    ? data
    : Array.isArray(data?.keywords)
      ? data.keywords
      : Array.isArray(data?.items)
        ? data.items
        : typeof data === 'string'
          ? data.split(/[\r\n,，、;；]+/)
          : [data]
  return [...new Set(values.map(keywordText).filter(Boolean))]
}
function responseData(res) { return res?.data ?? res ?? {} }
function currentUserId() { return localStorage.getItem('userId') }
function documentTitle(doc) { return doc?.title || doc?.name || '未命名文档' }
function formatDate(value) { return value ? String(value).replace('T', ' ').slice(0, 16) : '刚刚更新' }
function incrementOperation() { operationCount.value += 1; localStorage.setItem('smartdoc_toolbox_operations', String(operationCount.value)) }

async function fetchDocuments() {
  const userId = currentUserId()
  if (!userId) { router.push('/login'); return }
  pageLoading.value = true
  try {
    const kbPromise = kbApi.list({ suppressGlobalError: true })
      .then(res => responseData(res) || [])
      .catch(err => {
        console.warn('读取知识库列表失败', err)
        return []
      })
    let lastError
    for (let attempt = 0; attempt < 2; attempt += 1) {
      try {
        const [res, kbList] = await Promise.all([
          docApi.getUserDocs(userId, { suppressGlobalError: true }),
          kbPromise
        ])
        documents.value = responseData(res) || []
        knowledgeBases.value = Array.isArray(kbList) ? kbList : []
        if (selectedKbId.value !== 'ALL' && !knowledgeBases.value.some(kb => String(kb.id) === selectedKbId.value)) {
          selectedKbId.value = 'ALL'
        }
        return
      } catch (error) {
        lastError = error
        if (attempt === 0) await new Promise(resolve => setTimeout(resolve, 400))
      }
    }
    throw lastError
  } catch (error) {
    console.error('读取文档列表失败', error)
    ElMessage.error('读取文档列表失败，请稍后重试')
  } finally { pageLoading.value = false }
}

function onKbChange() {
  if (!selectedDocumentId.value) return
  const stillVisible = filteredDocuments.value.some(doc => String(doc.id) === selectedDocumentId.value)
  if (!stillVisible) {
    selectedDocumentId.value = ''
    workingContent.value = ''
    result.value = ''
    resultCanApply.value = false
  }
}

async function loadSelectedDocument() {
  if (!selectedDocumentId.value) return
  pageLoading.value = true
  try {
    const detail = responseData(await docApi.getDocDetail(selectedDocumentId.value))
    workingContent.value = detail.content || ''
    if (!workingContent.value) ElMessage.info('该文件尚未提取正文；可直接使用 OCR、PDF 或 Word 表格工具处理原始文件')
  } catch (error) { ElMessage.error('读取文档正文失败') } finally { pageLoading.value = false }
}

function clearSelection() { selectedDocumentId.value = ''; compareDocumentId.value = ''; workingContent.value = ''; result.value = ''; resultCanApply.value = false }

async function saveToDocument() {
  if (!selectedDocumentId.value || !workingContent.value.trim()) return
  saving.value = true
  try {
    const document = documents.value.find(item => String(item.id) === selectedDocumentId.value)
    await docApi.updateDoc(selectedDocumentId.value, { title: documentTitle(document), content: workingContent.value, changeLog: `通过文档工具箱完成${selectedTool.value?.name || '内容更新'}` })
    ElMessage.success('已保存为文档新版本，可在编辑器版本历史中恢复')
    incrementOperation()
  } catch (error) { ElMessage.error('保存失败，请稍后重试') } finally { saving.value = false }
}

function normalizeText(text) {
  const seen = new Set()
  return text.replace(/\r\n/g, '\n').split('\n').map(line => line.replace(/[\u3000]/g, ' ').replace(/[ \t]+/g, ' ').trim()).filter((line, index, list) => {
    if (!line) return index > 0 && Boolean(list[index - 1])
    const key = line.replace(/\s/g, '')
    if (seen.has(key)) return false
    seen.add(key); return true
  }).join('\n').replace(/\n{3,}/g, '\n\n').trim()
}

function applyFormat(text) {
  const cleaned = normalizeText(text)
  const lines = cleaned.split('\n')
  const config = { formal: { title: '正式报告', spacing: '1.75', indent: '　　' }, clear: { title: '清晰阅读', spacing: '1.9', indent: '' }, compact: { title: '紧凑笔记', spacing: '1.35', indent: '' } }[formatPreset.value]
  const body = lines.map((line, index) => {
    if (/^(第[一二三四五六七八九十\d]+[章节]|[一二三四五六七八九十\d]+[、.]|#+\s)/.test(line)) return `## ${line.replace(/^#+\s*/, '')}`
    return index === 0 && line.length < 40 ? `# ${line}` : `${config.indent}${line}`
  }).join('\n\n')
  return `<!-- SmartDoc ${config.title}排版｜行距 ${config.spacing} -->\n${body}`
}

function maskSensitive(text) {
  return text
    .replace(/(?<!\d)1[3-9]\d{9}(?!\d)/g, value => `${value.slice(0, 3)}****${value.slice(-4)}`)
    .replace(/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/g, value => `${value.slice(0, Math.min(2, value.indexOf('@')))}***${value.slice(value.indexOf('@'))}`)
    .replace(/(?<!\d)\d{6}(?:18|19|20)?\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[0-9Xx](?!\d)/g, value => `${value.slice(0, 6)}********${value.slice(-4)}`)
}

function compareText(left, right, leftTitle, rightTitle) {
  const leftLines = normalizeText(left).split('\n').filter(Boolean)
  const rightLines = normalizeText(right).split('\n').filter(Boolean)
  const leftSet = new Set(leftLines); const rightSet = new Set(rightLines)
  const shared = leftLines.filter(line => rightSet.has(line)); const removed = leftLines.filter(line => !rightSet.has(line)); const added = rightLines.filter(line => !leftSet.has(line))
  const similarity = Math.round((shared.length * 2 / Math.max(leftLines.length + rightLines.length, 1)) * 100)
  const show = (items) => items.slice(0, 10).map(item => `• ${item}`).join('\n') || '• 无'
  return `对比完成：${leftTitle} ↔ ${rightTitle}\n\n相似度：${similarity}%\n相同段落：${shared.length} 条｜新增：${added.length} 条｜删除：${removed.length} 条\n\n【${rightTitle} 新增内容】\n${show(added)}\n\n【${leftTitle} 独有内容】\n${show(removed)}\n\n【共同内容】\n${show(shared)}`
}

function downloadText(content, extension) {
  const blob = new Blob([content], { type: 'text/plain;charset=utf-8' })
  const url = URL.createObjectURL(blob); const link = document.createElement('a')
  const title = documents.value.find(doc => String(doc.id) === selectedDocumentId.value)
  link.href = url; link.download = `${documentTitle(title).replace(/[\\/:*?"<>|]/g, '_') || 'SmartDoc文档'}.${extension}`; link.click(); URL.revokeObjectURL(url)
}
function splitTranslationText(content, maxLength = 2600) {
  const chunks = []; let current = ''
  for (const paragraph of String(content || '').split(/\n{2,}/)) {
    const normalized = paragraph.trim()
    if (!normalized) continue
    if ((current + '\n\n' + normalized).length <= maxLength) { current += `${current ? '\n\n' : ''}${normalized}`; continue }
    if (current) { chunks.push(current); current = '' }
    for (let start = 0; start < normalized.length; start += maxLength) chunks.push(normalized.slice(start, start + maxLength))
  }
  if (current) chunks.push(current)
  return chunks.length ? chunks : [String(content || '')]
}

async function translateDocument(content) {
  if (sourceLanguage.value !== 'auto' && sourceLanguage.value === targetLanguage.value) throw new Error('源语言和目标语言不能相同')
  const style = { faithful: '忠实准确，术语前后一致', natural: '自然流畅，符合目标语言表达习惯', formal: '正式专业，适合报告和商务文档' }[translationStyle.value]
  const chunks = splitTranslationText(content)
  const translated = []
  for (let index = 0; index < chunks.length; index += 1) {
    result.value = `正在翻译第 ${index + 1} / ${chunks.length} 段…`
    const prompt = `你是一名专业文档翻译。请将以下文本从${sourceLanguageName()}翻译为${languageName(targetLanguage.value)}。要求：${style}；保留原有段落、标题、编号、列表、表格文字和专业术语；只输出译文，不要解释、前言或 Markdown 代码块。\n\n原文：\n${chunks[index]}`
    const payload = responseData(await aiApi.chatText(prompt, 'deepseek-chat'))
    const text = typeof payload === 'string' ? payload : (payload.finalAnswer || payload.answer || payload.content || '')
    if (!String(text).trim()) throw new Error(`第 ${index + 1} 段未返回译文`)
    translated.push(String(text).trim())
  }
  return translated.join('\n\n')
}

async function onQuickToolFileSelected(event) {
  const rawFile = event.target.files?.[0]
  if (!rawFile) return
  quickUploading.value = true
  try {
    const uploaded = responseData(await fileApi.upload(rawFile))
    const fileId = uploaded.fileId || uploaded.id
    if (!fileId) throw new Error('文件上传失败，未返回文件 ID')
    const createPayload = { title: rawFile.name, fileId, category: 'toolbox-upload' }
    if (selectedKbId.value && selectedKbId.value !== 'ALL') createPayload.knowledgeBaseId = selectedKbId.value
    const created = responseData(await docApi.createDoc(createPayload))
    const documentId = created.id || created.documentId
    if (!documentId) throw new Error('文档记录创建失败')
    await fetchDocuments()
    selectedDocumentId.value = String(documentId)
    const detail = responseData(await docApi.getDocDetail(documentId))
    workingContent.value = detail.content || ''
    ElMessage.success(`已上传并选中：${rawFile.name}`)
  } catch (error) {
    ElMessage.error(error?.message || '文件上传失败')
  } finally {
    event.target.value = ''
    quickUploading.value = false
  }
}

async function runFileJob(toolType) {
  if (!selectedDocumentId.value) { ElMessage.warning('请先选择或上传源文件'); return }
  const ids = [selectedDocumentId.value]
  if (toolType === 'PDF_MERGE') {
    if (!compareDocumentId.value) { ElMessage.warning('请选择第二份 PDF 文档'); return }
    ids.push(compareDocumentId.value)
  }
  const submitted = responseData(await docApi.submitToolboxJob({ toolType, documentIds: ids, pages: toolType === 'PDF_SPLIT' ? pdfPages.value : undefined }))
  result.value = '任务已进入队列，正在处理…'; resultCanApply.value = false
  taskState.value = { visible: true, status: 'running', progress: 0, message: '任务已进入队列，正在等待处理。' }
  for (let index = 0; index < 90; index++) {
    await new Promise(resolve => setTimeout(resolve, 1200))
    const job = responseData(await docApi.getToolboxJob(submitted.jobId))
    result.value = `${job.message}\n\n当前进度：${job.progress}%`
    taskState.value = { visible: true, status: 'running', progress: Number(job.progress) || 0, message: job.message || '正在处理文档。' }
    if (job.status === 'SUCCESS') {
      const blob = await docApi.downloadToolboxJob(job.jobId)
      const url = URL.createObjectURL(blob); const link = document.createElement('a')
      link.href = url; link.download = job.fileName; link.click(); URL.revokeObjectURL(url)
      if (toolType === 'OCR') {
        const recognized = (await blob.text()).trim()
        result.value = recognized || 'OCR 识别完成，结果文件已开始下载。'
        resultCanApply.value = Boolean(recognized)
      } else {
        result.value += '\n\n结果文件已开始下载。'
      }
      taskState.value = { visible: true, status: 'success', progress: 100, message: '结果文件已生成并开始下载。' }
      return
    }
    if (job.status === 'FAILED') throw new Error(job.message)
  }
  throw new Error('任务处理超时，请稍后重试')
}

async function runTool() {
  const tool = selectedTool.value
  const fileTool = ['ocr', 'pdf', 'table', 'convert'].includes(tool?.id)
  if (!tool || (!workingContent.value.trim() && !(fileTool && selectedDocumentId.value))) {
    ElMessage.warning('请先选择文档或输入待处理文本'); return
  }
  running.value = true; result.value = ''; resultCanApply.value = false
  taskState.value = { visible: true, status: 'running', progress: 8, message: `正在执行${tool.name}。` }
  try {
    if (tool.id === 'ocr') { await runFileJob('OCR') }
    else if (tool.id === 'table') { await runFileJob('WORD_TABLE_EXCEL') }
    else if (tool.id === 'pdf') { await runFileJob(pdfOperation.value === 'merge' ? 'PDF_MERGE' : 'PDF_SPLIT') }
    else if (tool.id === 'translate') { result.value = await translateDocument(workingContent.value); resultCanApply.value = true }
    else if (tool.id === 'mindmap') {
      const prompt = `请基于以下内容生成结构清晰的 Mermaid mindmap 代码。要求：只输出以 mindmap 开头的 Mermaid 代码本身，不要解释文字，不要 Markdown 代码围栏。\n\n内容：\n${workingContent.value.slice(0, 12000)}`
      const data = responseData(await aiApi.chatText(prompt, 'deepseek-chat'))
      const raw = typeof data === 'string' ? data : (data.content || data.answer || data.finalAnswer || JSON.stringify(data))
      result.value = String(raw).replace(/^```(?:mermaid)?\s*/i, '').replace(/```\s*$/, '').trim()
    }
    else if (tool.id === 'clean') { result.value = normalizeText(workingContent.value); resultCanApply.value = true }
    else if (tool.id === 'format') { result.value = applyFormat(workingContent.value); resultCanApply.value = true }
    else if (tool.id === 'mask') { result.value = maskSensitive(workingContent.value); resultCanApply.value = true }
    else if (tool.id === 'compare') {
      if (!compareDocumentId.value) { ElMessage.warning('请选择第二份文档'); return }
      const other = responseData(await docApi.getDocDetail(compareDocumentId.value))
      result.value = compareText(workingContent.value, other.content || '', documentTitle(documents.value.find(doc => String(doc.id) === selectedDocumentId.value)), documentTitle(other))
    } else if (tool.id === 'summary') {
      const data = responseData(await aiApi.summarizeText(workingContent.value, 300)); result.value = typeof data === 'string' ? data : (data.summary || data.content || JSON.stringify(data)); resultCanApply.value = true
    } else if (tool.id === 'keywords') {
      const data = responseData(await aiApi.extractKeywords(workingContent.value, 8))
      const words = keywordList(data)
      if (!words.length) throw new Error('未能提取有效关键词，请重试')
      result.value = `关键词\n\n${words.map((word, index) => `${index + 1}. ${word}`).join('\n')}`
    } else if (tool.id === 'proofread') {
      const prompt = `你是一名专业的中文文字校对编辑。请修正下面文本中的错别字、漏字、语病和明显标点错误，保持原意、语气和段落结构不变。重要：只直接输出校对修改后的完整正文，不要输出任何分析报告、修改说明、编号列表或前言。\n\n原文：\n${workingContent.value.slice(0, 12000)}`
      const data = responseData(await aiApi.chatText(prompt, 'deepseek-chat'))
      const text = typeof data === 'string' ? data : (data.content || data.answer || data.finalAnswer || '')
      if (!String(text).trim()) throw new Error('未能生成校对结果，请重试')
      result.value = String(text).trim()
      resultCanApply.value = true
    } else if (tool.id === 'convert') {
      const source = documents.value.find(doc => String(doc.id) === selectedDocumentId.value)
      const sourceTitle = documentTitle(source)
      const sourceName = sourceTitle.toLowerCase()
      if (exportFormat.value === 'txt' || exportFormat.value === 'md') {
        if (!workingContent.value.trim()) { ElMessage.warning('TXT 或 Markdown 导出需要可编辑的文档正文'); return }
        downloadText(workingContent.value, exportFormat.value)
        result.value = `已生成 ${exportFormat.value.toUpperCase()} 文件并开始下载。`
      } else if (exportFormat.value === 'pdf') {
        if (source?.fileId && sourceName.endsWith('.docx')) {
          await runFileJob('DOCX_TO_PDF')
        } else {
          if (!workingContent.value.trim()) throw new Error('请先输入正文或选择已有文档后再导出 PDF')
          const blob = await docApi.exportToolboxContent({ title: sourceTitle, content: workingContent.value, format: 'pdf' })
          const url = URL.createObjectURL(blob); const link = document.createElement('a')
          link.href = url; link.download = `${sourceTitle.replace(/[\\/:*?"<>|]/g, '_') || 'SmartDoc文档'}.pdf`; link.click(); URL.revokeObjectURL(url)
          result.value = '已根据当前正文生成 PDF 文件并开始下载。'
        }
      } else {
        if (source?.fileId && sourceName.endsWith('.pdf')) {
          await runFileJob('PDF_TO_DOCX')
          result.value += '\n\n提示：PDF 转 Word 提取可编辑正文，不保证保留原始版式。'
        } else {
          if (!workingContent.value.trim()) throw new Error('请先输入正文或选择已有文档后再导出 Word')
          const blob = await docApi.exportToolboxContent({ title: sourceTitle, content: workingContent.value, format: 'docx' })
          const url = URL.createObjectURL(blob); const link = document.createElement('a')
          link.href = url; link.download = `${sourceTitle.replace(/[\\/:*?"<>|]/g, '_') || 'SmartDoc文档'}.docx`; link.click(); URL.revokeObjectURL(url)
          result.value = '已根据当前正文生成 Word (.docx) 文件并开始下载。'
        }
      }
    } else if (tool.id === 'ppt') {
      const title = documentTitle(documents.value.find(doc => String(doc.id) === selectedDocumentId.value))
      const html = await aiApi.previewPpt({ outline: workingContent.value.slice(0, 12000), theme: pptTheme.value, title, model: 'deepseek-chat' })
      const popup = window.open('', '_blank')
      if (popup) {
        popup.document.write(html); popup.document.close(); result.value = '演示稿已在新标签页打开。'
      } else {
        const blob = new Blob([html], { type: 'text/html;charset=utf-8' })
        const url = URL.createObjectURL(blob); const link = document.createElement('a')
        link.href = url; link.download = `${title.replace(/[\\/:*?"<>|]/g, '_') || 'SmartDoc演示稿'}.html`; link.click(); URL.revokeObjectURL(url)
        result.value = '浏览器拦截了弹窗，已改为直接下载 HTML 演示稿文件，双击即可用浏览器全屏播放。'
      }
    }
    incrementOperation();
    if (taskState.value.status !== 'success') taskState.value = { visible: true, status: 'success', progress: 100, message: `${tool.name}已完成，可以查看处理结果。` }
    ElMessage.success(`${tool.name}已完成`)
  } catch (error) {
    const message = error?.userMessage || error?.message || `${tool.name}执行失败，请稍后重试`
    taskState.value = { visible: true, status: 'failed', progress: taskState.value.progress, message }
    ElMessage.error(message)
  } finally { running.value = false }
}
async function copyResult() { try { await navigator.clipboard.writeText(result.value); ElMessage.success('处理结果已复制') } catch (error) { ElMessage.warning('复制失败，请手动复制') } }
function applyResult() { workingContent.value = result.value; resultCanApply.value = false; ElMessage.success('已应用到编辑区，确认后可保存为新版本') }

onMounted(async () => {
  await fetchDocuments()
  if (route.query.focus === 'knowledge') {
    await nextTick()
    window.setTimeout(scrollToProductivity, 250)
  }
})
</script>

<style scoped>
.toolbox-page{min-height:100vh;padding:30px 34px 38px;background:#fbfaf8;color:#3f3a4b;font-family:"Microsoft YaHei",sans-serif}.toolbox-header{max-width:1500px;margin:0 auto 20px;display:flex;justify-content:space-between;gap:20px;align-items:center}.back-link{border:0;background:transparent;padding:0;color:#827896;cursor:pointer;font-size:13px;display:inline-flex;align-items:center;gap:5px}.title-row{display:flex;gap:13px;align-items:center;margin-top:11px}.title-mark{height:46px;width:46px;display:grid;place-items:center;border-radius:14px;background:#ffffff;border:1px solid rgba(14, 116, 184, .24);box-shadow:0 6px 16px rgba(14, 116, 184, .12);overflow:hidden;padding:3px;box-sizing:border-box}.title-mark--btn{cursor:pointer;transition:transform .16s ease}.title-mark--btn:hover{transform:translateY(-1px)}.title-mark-img{width:100%;height:100%;object-fit:contain;display:block}.title-row h1{font-size:25px;letter-spacing:.3px;margin:0 0 5px;font-weight:700}.title-row p{margin:0;color:#948da0;font-size:13px}.header-actions{display:flex;gap:10px}.toolbox-hero{max-width:1500px;margin:0 auto 22px;padding:26px 31px;border-radius:24px;background:linear-gradient(120deg,#e1f2fa 0%,#f7f1f1 52%,#dfced6 100%);display:flex;justify-content:space-between;align-items:center;overflow:hidden;position:relative}.toolbox-hero:after{content:"";position:absolute;width:200px;height:200px;border-radius:50%;right:22%;top:-105px;background:#fff7;}.hero-copy{position:relative;z-index:1}.eyebrow,.pane-kicker{font-size:10px;letter-spacing:1.4px;font-weight:700;color:#847a9a}.hero-copy h2{font-size:22px;margin:8px 0;color:#574f66}.hero-copy p{font-size:13px;color:#756e7d;margin:0}.hero-stats{display:flex;position:relative;z-index:1;background:#ffffff92;border:1px solid #fff;padding:10px 4px;border-radius:17px}.hero-stats div{min-width:83px;padding:3px 12px;text-align:center;border-right:1px solid #e3dce5}.hero-stats div:last-child{border-right:0}.hero-stats strong{display:block;font-size:19px;color:#74698e}.hero-stats span{font-size:11px;color:#887f8f}.workspace-grid{max-width:1500px;margin:0 auto;display:grid;grid-template-columns:minmax(260px,.85fr) minmax(440px,1.5fr) minmax(290px,.95fr);gap:16px}.document-pane,.tools-pane,.operation-pane{border:1px solid #ebe5ea;border-radius:20px;background:#fff;padding:20px;box-shadow:0 8px 28px #7a6d8a0b}.pane-heading{display:flex;justify-content:space-between;align-items:start;margin-bottom:16px}.pane-heading h3{margin:4px 0 0;font-size:17px;color:#4b4655}.selection-hint{font-size:11px;line-height:25px;color:#8a8194}.doc-selector-stack{display:flex;flex-direction:column;gap:10px}.selector-field{display:flex;flex-direction:column;gap:5px}.selector-label{display:flex;justify-content:space-between;align-items:center;font-size:11px;font-weight:600;color:#6f687a;line-height:1.2}.selector-count{font-size:11px;font-weight:400;color:#9b93a5}.document-select{width:100%}.option-row{display:flex;justify-content:space-between;align-items:center;gap:12px;min-width:0}.option-row span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;min-width:0;flex:1}.option-row small{color:#a19baa;flex-shrink:0;white-space:nowrap}.doc-preview{margin:14px 0 12px;min-height:104px;padding:13px;border-radius:14px;background:#faf8fa;color:#716a78;overflow:hidden}.doc-preview p{font-size:12px;line-height:1.75;margin:7px 0 0;display:-webkit-box;-webkit-line-clamp:4;-webkit-box-orient:vertical;overflow:hidden}.preview-label{font-size:10px;letter-spacing:1px;color:#9a8da8}.doc-preview.empty{display:flex;flex-direction:column;align-items:center;justify-content:center;gap:6px;text-align:center;background:#fcfbfa;color:#aaa2af}.doc-preview.empty strong{font-size:12px;color:#827990}.doc-preview.empty span{font-size:11px;line-height:1.5}.content-input :deep(.el-textarea__inner){background:#fdfcfd;border-color:#ece5ef;line-height:1.7;font-size:12px;color:#5f5969}.document-actions{display:flex;gap:8px;margin-top:12px}.document-actions .el-button{flex:1;margin:0}.tool-groups{display:flex;flex-direction:column;gap:18px}.group-label{display:flex;align-items:center;gap:7px;font-size:12px;color:#847b8d;margin-bottom:9px;font-weight:600}.group-label span{width:8px;height:8px;border-radius:50%}.tool-card-grid{display:grid;grid-template-columns:1fr 1fr;gap:9px}.tool-card{position:relative;text-align:left;border:1px solid #eee9ef;background:#fff;border-radius:14px;padding:12px 30px 12px 11px;min-height:66px;cursor:pointer;transition:.2s;display:flex;gap:9px;align-items:center}.tool-card:hover,.tool-card.active{border-color:#aca0ce;background:#faf8fe;box-shadow:0 6px 16px #76678f17}.tool-card.active:after{content:"";position:absolute;right:9px;width:6px;height:6px;border-radius:50%;background:#74698e}.tool-icon{height:34px;width:34px;border-radius:11px;display:grid;place-items:center;flex:none;font-size:16px}.tool-card-copy{display:flex;flex-direction:column;min-width:0;gap:3px}.tool-card strong{font-size:12px;color:#59515f}.tool-card small{font-size:10px;color:#a098a8;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.tool-arrow{display:none}.tool-card em{position:absolute;top:7px;right:8px;font-style:normal;font-size:9px;color:#b09ca6;background:#f8eced;padding:2px 4px;border-radius:4px}.operation-pane{display:flex;flex-direction:column}.operation-description{font-size:12px;line-height:1.7;color:#837b8b;margin:0 0 18px}.setting-block{padding:13px;border-radius:14px;background:#faf9f8;border:1px solid #f0ebee}.setting-block label{display:block;font-size:12px;font-weight:600;color:#625a68;margin-bottom:10px}.preset-group{display:flex;flex-wrap:wrap;gap:6px}.preset-group :deep(.el-radio-button__inner){border:1px solid #e8e1eb!important;border-radius:8px!important;box-shadow:none!important;font-size:11px;padding:7px 9px;color:#7b7283}.preset-group :deep(.el-radio-button:first-child .el-radio-button__inner){border-left:1px solid #e8e1eb}.preset-group :deep(.el-radio-button__original-radio:checked + .el-radio-button__inner){background:#84799f;border-color:#84799f!important;color:#fff}.helper-text{font-size:11px;line-height:1.65;color:#958d9c;margin:11px 0 0}.scope-card{display:flex;gap:7px;align-items:flex-start;padding:10px;background:#fff;border-radius:9px;color:#7b7283;font-size:11px;line-height:1.45}.scope-card .el-icon{color:#7e729b;margin-top:1px}.planned-state{text-align:center;padding:22px 8px;color:#8f8695}.planned-icon{margin:auto auto 9px;width:40px;height:40px;border-radius:50%;display:grid;place-items:center;background:#f2edf3;color:#a08a96}.planned-state strong{font-size:13px;color:#716878}.planned-state p{font-size:11px;line-height:1.7;margin:8px 0 0}.run-button{width:100%;margin-top:16px;height:40px;background:#74698e;border-color:#74698e;border-radius:11px}.run-button:hover{background:#675d7f;border-color:#675d7f}.empty-operation{flex:1;min-height:230px;display:grid;place-items:center;align-content:center;color:#b0a8b6;text-align:center;gap:9px}.empty-operation p{font-size:12px}.result-panel{margin-top:17px;border-top:1px dashed #e5dfe7;padding-top:13px}.result-heading{display:flex;justify-content:space-between;align-items:center;font-size:12px;color:#756c7e;font-weight:600}.result-panel pre{margin:9px 0 0;max-height:218px;overflow:auto;padding:11px;border-radius:10px;white-space:pre-wrap;word-break:break-word;background:#f8f7f5;color:#655e6b;font:11px/1.7 "Microsoft YaHei",sans-serif}.result-actions{display:flex;justify-content:flex-end;gap:7px;margin-top:8px}.capability-note{max-width:1500px;margin:16px auto 0;padding:12px 16px;display:flex;gap:8px;align-items:flex-start;border-radius:13px;background:#f5f2f6;color:#847b8c;font-size:11px;line-height:1.7}.capability-note .el-icon{color:#8a7ba9;margin-top:2px;flex:none}.capability-note strong{color:#696075}@media(max-width:1120px){.workspace-grid{grid-template-columns:1fr 1fr}.operation-pane{grid-column:span 2}.toolbox-header,.toolbox-hero{align-items:flex-start}.hero-stats{margin-top:18px}.toolbox-hero{flex-direction:column}}@media(max-width:720px){.toolbox-page{padding:20px 14px}.toolbox-header{flex-direction:column}.header-actions{width:100%}.header-actions .el-button{flex:1}.workspace-grid{grid-template-columns:1fr}.operation-pane{grid-column:auto}.tool-card-grid{grid-template-columns:1fr}.hero-stats{width:100%;box-sizing:border-box;justify-content:space-between}.hero-stats div{min-width:0;flex:1;padding:3px}.title-row h1{font-size:21px}}
.hidden-file-input{display:none}.quick-upload-row{display:flex;align-items:center;gap:8px;margin:10px 0 6px;flex-wrap:wrap}.quick-upload-row small{font-size:11px;color:#526a7e;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:210px}
.translate-settings label{display:block;margin:14px 0 8px;font-size:12px;color:#776e80;font-weight:600}.translate-settings label:first-child{margin-top:0}.language-row{display:grid;grid-template-columns:minmax(0,1fr) 22px minmax(0,1fr);gap:7px;align-items:center}.language-arrow{justify-self:center;color:#8c80a0}.translate-settings .preset-group{display:flex;flex-wrap:wrap;gap:6px;align-items:center}.translate-settings .preset-group :deep(.el-radio-button){display:flex;margin:0!important}.translate-settings .preset-group :deep(.el-radio-button__inner){min-height:32px;box-sizing:border-box;display:flex;align-items:center;justify-content:center}

/* 未接入工具统一使用低对比灰阶，并禁止交互，避免把占位功能误认为可执行能力。 */
.tool-card.is-planned,
.tool-card.is-planned:hover {
  cursor: not-allowed;
  border-color: #e7e5e2;
  background: #f7f7f5;
  box-shadow: none;
  opacity: .78;
}
.tool-card.is-planned .tool-icon {
  color: #8299ab !important;
  background: #e3eef4 !important;
}
.tool-card.is-planned strong { color: #526a7e; }
.tool-card.is-planned small { color: #8299ab; }
.tool-card.is-planned em { color: #526a7e; background: #e3eef4; }

/* 工具箱在 AppShell 固定侧边栏右侧主区域自然滚动 */
.toolbox-page {
  min-height: 100%;
  background: transparent;
}
</style>
