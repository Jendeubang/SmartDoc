<template>
  <AppShell active="workbench" chat-layout>
    <div class="chat-layout">
      <!-- 右侧对话主工作区：顶部栏 + 上方可滚动回答区 + 底部固定输入栏 -->
      <div class="chat-main" :class="{ 'chat-main--docked': isDocked }">
        <header class="wb-topbar">
          <div class="wb-top-left">
            <!-- Item 13: 场景助手预设选择 -->
            <div class="space-switcher">
              <el-icon><MagicStick /></el-icon>
              <el-select v-model="selectedPresetId" size="small" placeholder="通用知识助手" clearable class="space-select" style="width:146px" @change="onPresetChanged">
                <el-option label="通用知识助手（默认）" value="" />
                <el-option v-for="p in presets" :key="p.id" :label="p.name" :value="p.id" />
              </el-select>
              <button type="button" class="preset-gear-btn" title="管理场景助手预设" @click="presetDialogVisible = true">⚙️</button>
            </div>
          </div>

          <div v-if="currentConversationTitle" class="wb-top-center">
            <strong class="conv-title-text">{{ currentConversationTitle }}</strong>
          </div>

          <div class="wb-top-actions">
            <button class="ghost-link" type="button" @click="newConversation"><el-icon><EditPen /></el-icon>新对话</button>
          </div>
        </header>

        <!-- 上方独立滚动区域 -->
        <div ref="scrollRef" class="wb-scroll-area" @scroll="onBodyScroll">
          <!-- 未输入且无消息时：居中欢迎态 -->
          <div v-if="!isDocked" class="welcome-center">
            <section class="welcome">
              <div class="welcome-mark"><img src="/smartdoc-icon.png" alt="SmartDoc" class="welcome-logo-img" /></div>
              <h1>企业知识助手</h1>
            </section>
          </div>

          <!-- 开始输入或已有对话时：上方对话记录可滚动展示 -->
          <div v-else class="chat-stream-wrap">
            <div v-if="!messages.length" class="typing-ready-hint">
              <img src="/smartdoc-icon.png" alt="SmartDoc" class="hint-logo-img" />
              <span>正在准备向「{{ selectedKb?.name || (selectedKbId === '__ALL__' ? '当前空间全部知识库' : '企业知识库') }}」提问，按 Enter 发送…</span>
            </div>

            <section v-else class="message-list" aria-live="polite">
              <div v-for="(message, index) in messages" :key="message.id || index" class="message-row" :class="message.role">
                <!-- 用户消息：右侧气泡（参考豆包/ChatGPT风格） -->
                <template v-if="message.role === 'user'">
                  <div class="user-bubble-wrap">
                    <div class="user-bubble">{{ message.content }}</div>
                  </div>
                </template>

                <!-- 助手消息：左侧干净文档流 + 引用卡片 + 元数据与反馈 -->
                <template v-else>
                  <div class="message-avatar"><img src="/smartdoc-icon.png" alt="SmartDoc" class="avatar-logo-img" /></div>
                  <div class="message-main">
                    <div class="message-role">知识助手</div>
                    <div class="message-content" :class="{ 'message-content--error': message.isError }">
                      <template v-for="(seg, sIdx) in renderAnswerSegments(message.content)" :key="sIdx">
                        <button
                          v-if="seg.type === 'citation' && message.sources?.length"
                          type="button"
                          class="inline-cite-btn"
                          :title="`查看来源 [${seg.index}] 原文对照`"
                          @click="openCitationByIndex(message, index, seg.index)"
                        >{{ seg.raw }}</button>
                        <strong v-else-if="seg.type === 'strong'" class="answer-strong">{{ seg.text }}</strong>
                        <code v-else-if="seg.type === 'code'" class="answer-code">{{ seg.text }}</code>
                        <span v-else>{{ seg.text ?? seg.raw }}</span>
                      </template>
                    </div>

                    <div v-if="shouldShowSources(message)" class="source-chips-bar">
                      <span class="source-chips-label">参考文档</span>
                      <button
                        v-for="source in message.sources"
                        :key="`${message.id || index}-${source.segmentId || source.index}`"
                        type="button"
                        class="source-chip-btn"
                        :title="`点击查看《${source.title || '文档'}》原文`"
                        @click="openCitationDrawer(source, message, index)"
                      >
                        <el-icon><Document /></el-icon>
                        <span>[{{ source.index }}] {{ source.title || '文档' }}</span>
                      </button>
                    </div>

                    <div v-if="!message.isError && message.traceId" class="trace-bar trace-bar--clean">
                      <span class="fb-actions">
                        <button type="button" class="fb-btn" :class="{ active: message.feedbackRating === 'up' }" @click="rateMessage(message, 'up')">👍 有帮助</button>
                        <button type="button" class="fb-btn" :class="{ active: message.feedbackRating === 'down' }" @click="openDownFeedback(message, index)">👎 纠偏</button>
                      </span>
                    </div>
                  </div>
                </template>
              </div>

              <div v-if="asking && !streamingStarted" class="message-row assistant">
                <div class="message-avatar avatar-thinking"><img src="/smartdoc-icon.png" alt="SmartDoc" class="avatar-logo-img" /></div>
                <div class="message-main">
                  <div class="message-role">知识助手</div>
                  <div class="thinking-card">
                    <div class="thinking-head">
                      <span class="thinking-spinner" aria-hidden="true"></span>
                      <span class="thinking-label">{{ thinkingStageText }}</span>
                      <span class="thinking-dots" aria-hidden="true"><i></i><i></i><i></i></span>
                      <span class="thinking-timer">{{ thinkingElapsedText }}</span>
                    </div>
                    <div class="thinking-skeleton" aria-hidden="true">
                      <span class="sk-line sk-1"></span>
                      <span class="sk-line sk-2"></span>
                      <span class="sk-line sk-3"></span>
                    </div>
                  </div>
                </div>
              </div>
            </section>
          </div>
        </div>

        <!-- 底部固定输入栏（未输入时在欢迎区下方居中，一旦开始输入或有对话即永久钉在最下方） -->
        <div class="composer-dock" :class="{ 'composer-dock--pinned': isDocked }">
          <button
            v-if="isDocked && showScrollToBottom"
            type="button"
            class="scroll-bottom-btn"
            title="回到底部"
            @click="scrollToBottom(true)"
          >
            <el-icon><Bottom /></el-icon>
          </button>

          <div class="composer-block">
            <div class="composer">
              <div v-if="mentionDocs.length" class="mention-chips-bar">
                <span class="mention-bar-label">限定范围：</span>
                <el-tag
                  v-for="doc in mentionDocs"
                  :key="doc.id"
                  size="small"
                  closable
                  type="success"
                  @close="removeMentionDoc(doc.id)"
                >
                  @{{ doc.title }}
                </el-tag>
              </div>
              <el-input
                v-model="question"
                type="textarea"
                :autosize="{ minRows: isDocked ? 2 : 3, maxRows: 6 }"
                resize="none"
                maxlength="8000"
                placeholder="输入问题向知识库提问（支持多轮上下文追问、空间全库联合检索与 @指定文档）..."
                @keydown="onComposerKeydown"
              />
              <div class="composer-toolbar">
                <div class="composer-left">
                  <el-popover v-model:visible="modePopVisible" placement="top-start" :width="250" trigger="click">
                    <template #reference>
                      <button type="button" class="mode-pill mode-pill--clickable" :class="{ general: chatMode === 'general' }" title="点击切换问答模式">
                        <el-icon><ChatDotRound /></el-icon>
                        <span>{{ chatMode === 'general' ? '通用办公助手' : '知识库问答' }}</span>
                        <el-icon class="mode-caret"><ArrowDown /></el-icon>
                      </button>
                    </template>
                    <div class="mode-menu">
                      <button type="button" class="mode-menu-item" :class="{ active: chatMode === 'kb' }" @click="selectChatMode('kb')">
                        <div>
                          <strong>📚 知识库问答</strong>
                          <small>优先依据公司制度与文档作答并附出处</small>
                        </div>
                        <el-icon v-if="chatMode === 'kb'"><Check /></el-icon>
                      </button>
                      <button type="button" class="mode-menu-item" :class="{ active: chatMode === 'general' }" @click="selectChatMode('general')">
                        <div>
                          <strong>💬 通用办公助手</strong>
                          <small>起草通知、写周报、润色总结与自由对话</small>
                        </div>
                        <el-icon v-if="chatMode === 'general'"><Check /></el-icon>
                      </button>
                      <div class="mode-menu-divider"></div>
                      <button type="button" class="mode-menu-item" @click="goManageCurrentKb">
                        <div>
                          <strong>📂 管理当前知识库</strong>
                          <small>查看文档、重建索引或维护 FAQ</small>
                        </div>
                        <el-icon><ArrowRight /></el-icon>
                      </button>
                    </div>
                  </el-popover>
                  <el-select v-if="chatMode === 'kb'" v-model="selectedKbId" placeholder="选择知识库" :loading="loadingKbs" class="kb-select" @change="onKbChanged">
                    <el-option v-if="kbs.length > 1" label="🌐 当前空间全部知识库" value="__ALL__" />
                    <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
                  </el-select>
                  <el-popover v-if="chatMode === 'kb'" placement="top-start" :width="300" trigger="click" @show="loadScopeDocs">
                    <template #reference>
                      <button type="button" class="mention-trigger-btn" title="限定检索到指定文档">
                        @文档<span v-if="mentionDocs.length">({{ mentionDocs.length }})</span>
                      </button>
                    </template>
                    <div class="mention-popover">
                      <div class="mention-pop-title">选择要 @ 限定的文档（支持多选）</div>
                      <div v-if="loadingScopeDocs" class="mention-pop-empty">正在加载文档…</div>
                      <div v-else-if="!scopeDocs.length" class="mention-pop-empty">当前范围暂无文档</div>
                      <div v-else class="mention-doc-list">
                        <button
                          v-for="d in scopeDocs"
                          :key="d.id"
                          type="button"
                          class="mention-doc-item"
                          :class="{ selected: isMentioned(d.id) }"
                          @click="toggleMentionDoc(d)"
                        >
                          <span>{{ d.title }}</span>
                          <el-icon v-if="isMentioned(d.id)"><Check /></el-icon>
                        </button>
                      </div>
                    </div>
                  </el-popover>
                  <span v-if="selectedKb" class="sensitivity-tag" :class="selectedKb.sensitivityLevel">{{ levelLabel(selectedKb.sensitivityLevel) }}</span>
                  <span v-else-if="selectedKbId === '__ALL__'" class="sensitivity-tag">联合 {{ kbs.length }} 库</span>
                  <!-- Item 13: 非涉密库联网增强开关（涉密库强锁禁联网） -->
                  <button
                    type="button"
                    class="web-toggle-btn"
                    :class="{ on: webSearchEnabled && !isSensitiveScope, locked: isSensitiveScope }"
                    :disabled="isSensitiveScope"
                    :title="isSensitiveScope ? '涉密/机密知识库已强制禁止联网搜索，保障零出域' : '开启后将补充公开网络参考信息'"
                    @click="webSearchEnabled = !webSearchEnabled"
                  >
                    {{ isSensitiveScope ? '🔒 涉密禁联网' : (webSearchEnabled ? '🌐 联网已开' : '🌐 联网搜索') }}
                  </button>
                </div>
                <div class="composer-right">
                  <span class="route-hint">{{ selectedKb ? routeHint(selectedKb.sensitivityLevel) : (selectedKbId === '__ALL__' ? '最高密级自动路由' : '智能问答') }}</span>
                  <button type="button" class="send-button" :disabled="asking || !question.trim()" aria-label="发送问题" @click="send">
                    <el-icon v-if="!asking"><Top /></el-icon><el-icon v-else class="is-loading"><Loading /></el-icon>
                  </button>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>

    <el-dialog v-model="downFeedbackVisible" title="提交问答纠偏（用于沉淀标准 FAQ）" width="480px" destroy-on-close>
      <el-form label-position="top">
        <el-form-item label="问题分类">
          <el-select v-model="downForm.category" style="width:100%">
            <el-option label="回答不准确 / 存在幻觉" value="inaccurate" />
            <el-option label="知识库缺失该内容（知识盲区）" value="missing_info" />
            <el-option label="引用制度已过期" value="outdated" />
            <el-option label="引用来源错误" value="wrong_citation" />
            <el-option label="其他" value="other" />
          </el-select>
        </el-form-item>
        <el-form-item label="正确口径 / 纠偏说明">
          <el-input v-model="downForm.correction" type="textarea" :rows="4" placeholder="请补充正确答案或业务口径，管理员审核后可一键沉淀为 FAQ" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="downFeedbackVisible = false">取消</el-button>
        <el-button type="primary" :loading="submittingFb" @click="submitDownFeedback">提交反馈</el-button>
      </template>
    </el-dialog>

    <!-- Item 2: 引用原文右侧抽屉高亮对照 -->
    <el-drawer v-model="citationDrawerVisible" title="引用原文对照与高亮定位" size="560px" destroy-on-close>
      <div v-if="activeCitation" class="cite-drawer" v-loading="loadingCitationDoc">
        <div class="cite-header">
          <div>
            <h3>[{{ activeCitation.index }}] {{ activeCitation.title || '文档' }}</h3>
            <div class="cite-meta-row">
              <el-tag v-if="activeCitation.parentTitle" size="small" type="info">{{ activeCitation.parentTitle }}</el-tag>
              <el-tag v-if="activeCitation.parentExpanded" size="small" type="success">父子分段完整还原</el-tag>
              <span v-if="activeCitation.score" class="cite-score">相关度 {{ Number(activeCitation.score).toFixed(3) }}</span>
            </div>
          </div>
          <el-button v-if="activeCitation.documentId" size="small" plain @click="openSource(activeCitation)">打开编辑器</el-button>
        </div>

        <div class="cite-section">
          <div class="cite-section-title">命中精准片段（关键词高亮）</div>
          <div class="cite-text-box">
            <template v-for="(part, pIdx) in splitHighlightSegments(activeCitation.snippet, citationHighlightTerms)" :key="pIdx">
              <mark v-if="part.hit" class="cite-mark">{{ part.text }}</mark>
              <span v-else>{{ part.text }}</span>
            </template>
          </div>
        </div>

        <div v-if="activeCitation.fullContent && activeCitation.fullContent !== activeCitation.snippet" class="cite-section">
          <div class="cite-section-title">完整父段上下文（送入大模型原文）</div>
          <div class="cite-text-box cite-text-box--parent">
            <template v-for="(part, pIdx) in splitHighlightSegments(activeCitation.fullContent, citationHighlightTerms)" :key="pIdx">
              <mark v-if="part.hit" class="cite-mark">{{ part.text }}</mark>
              <span v-else>{{ part.text }}</span>
            </template>
          </div>
        </div>

        <div v-if="citationDocFullText" class="cite-section">
          <div class="cite-section-title">文档全文预览</div>
          <div class="cite-text-box cite-text-box--doc">
            <template v-for="(part, pIdx) in splitHighlightSegments(citationDocFullText, citationHighlightTerms)" :key="pIdx">
              <mark v-if="part.hit" class="cite-mark">{{ part.text }}</mark>
              <span v-else>{{ part.text }}</span>
            </template>
          </div>
        </div>
      </div>
    </el-drawer>

    <!-- Item 13: 场景助手预设管理对话框 -->
    <el-dialog v-model="presetDialogVisible" title="场景助手预设管理（Custom Agent Presets）" width="680px" destroy-on-close>
      <el-table :data="presets" size="small" style="margin-bottom:14px">
        <el-table-column prop="name" label="助手名称" width="140" />
        <el-table-column prop="description" label="场景说明" min-width="200" show-overflow-tooltip />
        <el-table-column prop="temperature" label="温度" width="65" />
        <el-table-column label="类型" width="75">
          <template #default="{ row }">
            <el-tag size="small" :type="row.isBuiltin ? 'info' : 'success'">{{ row.isBuiltin ? '内置' : '自定义' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="110">
          <template #default="{ row }">
            <el-button link size="small" type="primary" @click="usePresetFromDialog(row)">使用</el-button>
            <el-button v-if="!row.isBuiltin" link size="small" type="danger" @click="deletePresetItem(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-divider content-position="left">新建自定义场景助手</el-divider>
      <el-form label-position="top">
        <div style="display:grid;grid-template-columns:1fr 120px;gap:10px;">
          <el-form-item label="预设名称" required><el-input v-model="newPresetForm.name" placeholder="例如：法务合同审核助手" /></el-form-item>
          <el-form-item label="温度 (0~1)"><el-input-number v-model="newPresetForm.temperature" :min="0" :max="1" :step="0.05" size="small" style="width:100%" /></el-form-item>
        </div>
        <el-form-item label="场景说明"><el-input v-model="newPresetForm.description" placeholder="适用业务场景简述" /></el-form-item>
        <el-form-item label="系统提示词（System Prompt）" required>
          <el-input v-model="newPresetForm.systemPrompt" type="textarea" :rows="3" placeholder="定义回答口吻、结构与合规约束..." />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="presetDialogVisible = false">关闭</el-button>
        <el-button type="primary" :loading="savingPreset" @click="createPresetItem">新增自定义预设</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { kbApi, kbChatApi } from '../../api/knowledge'
import { docApi } from '../../api/document'
import { feedbackApi, presetApi, spaceApi } from '../../api/wecom'
import { extractHighlightTerms, splitHighlightSegments, renderAnswerSegments } from '../../utils/citationHighlight'

const ACTIVE_CONV_KEY = 'smartdoc_active_conversation'

const router = useRouter()
const sidebarCollapsed = ref(window.innerWidth < 960)
const spaces = ref([])
const selectedSpaceId = ref(localStorage.getItem('smartdoc_active_space') || '')
const kbs = ref([])
const selectedKbId = ref('')
const messages = ref([])
const conversations = ref([])
const conversationId = ref('')
const question = ref('')
const loadingKbs = ref(true)
const asking = ref(false)
const streamingStarted = ref(false)
const thinkingElapsedMs = ref(0)
let thinkingTimerHandle = null
const chatMode = ref('kb')
const modePopVisible = ref(false)
const scrollRef = ref(null)
const showScrollToBottom = ref(false)
const downFeedbackVisible = ref(false)
const submittingFb = ref(false)
const downForm = ref({ messageRef: null, traceId: '', question: '', originalAnswer: '', category: 'inaccurate', correction: '' })
const citationDrawerVisible = ref(false)
const activeCitation = ref(null)
const citationHighlightTerms = ref([])
const citationDocFullText = ref('')
const loadingCitationDoc = ref(false)
const scopeDocs = ref([])
const loadingScopeDocs = ref(false)
const mentionDocs = ref([])
const presets = ref([])
const selectedPresetId = ref('')
const webSearchEnabled = ref(false)
const presetDialogVisible = ref(false)
const savingPreset = ref(false)
const newPresetForm = ref({ name: '', description: '', systemPrompt: '', temperature: 0.2 })

// 一旦开始输入、存在消息或已打开历史会话，输入框立即固定在最底部，回答区在上方独立滚动
const isDocked = computed(() =>
  messages.value.length > 0
  || question.value.trim().length > 0
  || asking.value
  || Boolean(conversationId.value)
)

const turnCount = computed(() => Math.max(1, messages.value.filter(m => m.role === 'user').length))
const thinkingElapsedText = computed(() => `${(thinkingElapsedMs.value / 1000).toFixed(1)}s`)
const thinkingStageText = computed(() => {
  const sec = thinkingElapsedMs.value / 1000
  if (chatMode.value === 'general') {
    if (sec < 1.5) return '正在理解您的问题与上下文记忆'
    if (sec < 4.0) return '正在为您整理清晰易懂的回复'
    return '内容较丰富，正在加速生成中'
  }
  if (sec < 1.2) return '正在检索企业知识库相关资料'
  if (sec < 2.8) return '正在结合上下文记忆核对要点'
  if (sec < 5.5) return '正在为您整理清晰易懂的回答'
  return '内容较丰富，正在加速生成中'
})
const startThinkingTimer = () => {
  stopThinkingTimer()
  thinkingElapsedMs.value = 0
  const startedAt = Date.now()
  thinkingTimerHandle = setInterval(() => {
    thinkingElapsedMs.value = Date.now() - startedAt
  }, 150)
}
const stopThinkingTimer = () => {
  if (thinkingTimerHandle) {
    clearInterval(thinkingTimerHandle)
    thinkingTimerHandle = null
  }
}
const selectChatMode = mode => {
  chatMode.value = mode
  modePopVisible.value = false
  ElMessage.success(mode === 'general' ? '已切换为「通用办公助手」模式' : '已切换为「知识库问答」模式')
}
const goManageCurrentKb = () => {
  modePopVisible.value = false
  if (selectedKbId.value && selectedKbId.value !== '__ALL__') {
    router.push(`/knowledge/${selectedKbId.value}`)
  } else {
    router.push('/knowledge')
  }
}
const currentConversationTitle = computed(() => {
  if (!conversationId.value && !messages.value.length) return ''
  const found = conversations.value.find(c => c.id === conversationId.value)
  if (found?.title) return found.title
  const firstUser = messages.value.find(m => m.role === 'user')
  return firstUser?.content ? firstUser.content.slice(0, 28) : '当前对话'
})

const selectedKb = computed(() => kbs.value.find(kb => kb.id === selectedKbId.value))
const isSensitiveScope = computed(() => {
  if (selectedKbId.value === '__ALL__') {
    return kbs.value.some(k => ['SENSITIVE', 'RESTRICTED'].includes(k.sensitivityLevel))
  }
  return ['SENSITIVE', 'RESTRICTED'].includes(selectedKb.value?.sensitivityLevel)
})

const labels = { PUBLIC: '公开', INTERNAL: '内部', SENSITIVE: '敏感', RESTRICTED: '机密' }
const levelLabel = level => labels[level] || level || '内部'
const routeHint = level => (['SENSITIVE', 'RESTRICTED'].includes(level) ? '本地模型' : '按策略路由')

const formatConvTime = raw => {
  if (!raw) return ''
  const d = new Date(raw)
  if (Number.isNaN(d.getTime())) return ''
  const now = new Date()
  const isToday = d.getFullYear() === now.getFullYear()
    && d.getMonth() === now.getMonth()
    && d.getDate() === now.getDate()
  if (isToday) {
    const hh = String(d.getHours()).padStart(2, '0')
    const mm = String(d.getMinutes()).padStart(2, '0')
    return `${hh}:${mm}`
  }
  const month = d.getMonth() + 1
  const day = d.getDate()
  if (d.getFullYear() !== now.getFullYear()) {
    return `${d.getFullYear()}/${month}/${day}`
  }
  return `${month}/${day}`
}

const persistActiveConversation = id => {
  if (id) localStorage.setItem(ACTIVE_CONV_KEY, id)
  else localStorage.removeItem(ACTIVE_CONV_KEY)
  window.dispatchEvent(new CustomEvent('smartdoc-active-conv-changed'))
}

const loadKbsForSpace = async () => {
  loadingKbs.value = true
  try {
    const res = await kbApi.list()
    kbs.value = res.data || []
    const preferred = localStorage.getItem('smartdoc_last_kb')
    selectedKbId.value = kbs.value.some(kb => kb.id === preferred)
      ? preferred
      : (kbs.value.find(kb => kb.id === 'default')?.id || kbs.value[0]?.id || '')
  } finally {
    loadingKbs.value = false
  }
}

const handleResetWorkbench = () => { newConversation() }
const handleSidebarOpenConv = event => {
  if (event?.detail?.id) openConversation(event.detail)
}

onMounted(async () => {
  window.addEventListener('smartdoc-reset-workbench', handleResetWorkbench)
  window.addEventListener('smartdoc-open-conversation', handleSidebarOpenConv)
  try {
    const spRes = await spaceApi.list().catch(() => ({ data: [] }))
    spaces.value = spRes.data || []
    if (selectedSpaceId.value && !spaces.value.some(s => s.id === selectedSpaceId.value)) {
      selectedSpaceId.value = ''
    }
  } catch (_) { spaces.value = [] }

  await Promise.all([loadKbsForSpace(), loadPresets(), loadConversations()])

  // 自动恢复上次未结束的会话与上下文记忆
  const savedConvId = localStorage.getItem(ACTIVE_CONV_KEY)
  if (savedConvId) {
    const matched = conversations.value.find(c => c.id === savedConvId)
    if (matched) {
      await openConversation(matched, { silent: true })
    } else {
      persistActiveConversation('')
    }
  }
})

onUnmounted(() => {
  stopThinkingTimer()
  window.removeEventListener('smartdoc-reset-workbench', handleResetWorkbench)
  window.removeEventListener('smartdoc-open-conversation', handleSidebarOpenConv)
})

const loadPresets = async () => {
  try {
    const res = await presetApi.list()
    presets.value = res.data || []
  } catch (_) { presets.value = [] }
}

const onPresetChanged = () => {
  const p = presets.value.find(item => item.id === selectedPresetId.value)
  if (p && !isSensitiveScope.value && typeof p.webSearchEnabled === 'boolean') {
    webSearchEnabled.value = p.webSearchEnabled
  }
}

const usePresetFromDialog = row => {
  selectedPresetId.value = row.id
  onPresetChanged()
  presetDialogVisible.value = false
  ElMessage.success(`已切换场景助手：${row.name}`)
}

const createPresetItem = async () => {
  if (!newPresetForm.value.name.trim() || !newPresetForm.value.systemPrompt.trim()) {
    return ElMessage.warning('请填写预设名称与系统提示词')
  }
  savingPreset.value = true
  try {
    await presetApi.create(newPresetForm.value)
    ElMessage.success('自定义场景助手预设已保存')
    newPresetForm.value = { name: '', description: '', systemPrompt: '', temperature: 0.2 }
    await loadPresets()
  } finally { savingPreset.value = false }
}

const deletePresetItem = async row => {
  await ElMessageBox.confirm(`确认删除自定义预设「${row.name}」？`, '删除预设', { type: 'warning' })
  await presetApi.remove(row.id)
  if (selectedPresetId.value === row.id) selectedPresetId.value = ''
  ElMessage.success('已删除预设')
  await loadPresets()
}

const onSpaceChanged = async () => {
  localStorage.setItem('smartdoc_active_space', selectedSpaceId.value || '')
  await loadKbsForSpace()
}

const loadConversations = async () => {
  try {
    const res = await kbChatApi.conversations()
    conversations.value = res.data || []
    window.dispatchEvent(new CustomEvent('smartdoc-conversations-changed'))
  } catch (_) { conversations.value = [] }
}

const newConversation = () => {
  conversationId.value = ''
  persistActiveConversation('')
  messages.value = []
  question.value = ''
  showScrollToBottom.value = false
  nextTick(() => scrollRef.value?.scrollTo?.({ top: 0 }))
}

const onKbChanged = () => {
  localStorage.setItem('smartdoc_last_kb', selectedKbId.value || '')
  mentionDocs.value = []
  scopeDocs.value = []
}

const loadScopeDocs = async () => {
  loadingScopeDocs.value = true
  try {
    const targetIds = selectedKbId.value === '__ALL__'
      ? kbs.value.map(k => k.id).slice(0, 6)
      : (selectedKbId.value ? [selectedKbId.value] : [])
    const results = await Promise.allSettled(targetIds.map(id => kbApi.documents(id)))
    const merged = []
    const seen = new Set()
    for (const r of results) {
      if (r.status !== 'fulfilled') continue
      for (const d of (r.value.data || [])) {
        if (d.id && !seen.has(d.id)) {
          seen.add(d.id)
          merged.push({ id: d.id, title: d.title || '未命名文档' })
        }
      }
    }
    scopeDocs.value = merged
  } finally {
    loadingScopeDocs.value = false
  }
}

const isMentioned = docId => mentionDocs.value.some(d => d.id === docId)
const toggleMentionDoc = doc => {
  if (isMentioned(doc.id)) {
    mentionDocs.value = mentionDocs.value.filter(d => d.id !== doc.id)
  } else {
    mentionDocs.value = [...mentionDocs.value, doc]
  }
}
const removeMentionDoc = docId => {
  mentionDocs.value = mentionDocs.value.filter(d => d.id !== docId)
}

const onComposerKeydown = event => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    send()
  }
}

const onBodyScroll = () => {
  const el = scrollRef.value
  if (!el) return
  const distToBottom = el.scrollHeight - el.scrollTop - el.clientHeight
  showScrollToBottom.value = distToBottom > 120
}

const scrollToBottom = async (smooth = false) => {
  await nextTick()
  const el = scrollRef.value
  if (!el) return
  if (smooth && typeof el.scrollTo === 'function') {
    el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' })
  } else {
    el.scrollTop = el.scrollHeight
  }
  showScrollToBottom.value = false
}

const send = async () => {
  const text = question.value.trim()
  if (!text || asking.value) return
  if (!selectedKbId.value) { ElMessage.warning('请先选择知识库'); return }
  messages.value.push({ id: `u-${Date.now()}`, role: 'user', content: text })
  question.value = ''
  asking.value = true
  streamingStarted.value = false
  startThinkingTimer()
  const assistantMsg = {
    id: `a-${Date.now()}`, role: 'assistant', content: '', sources: [], traceId: '',
    provider: '', model: '', spaceName: '', expandedKeywords: [], parentChildApplied: false, rewrittenQuery: ''
  }
  scrollToBottom()
  const askPayload = {
    question: text,
    chatMode: chatMode.value,
    knowledgeBaseId: selectedKbId.value,
    knowledgeBaseIds: selectedKbId.value === '__ALL__' ? kbs.value.map(k => k.id) : undefined,
    mentionDocumentIds: chatMode.value === 'kb' && mentionDocs.value.length ? mentionDocs.value.map(d => d.id) : undefined,
    spaceId: selectedSpaceId.value || undefined,
    presetId: selectedPresetId.value || undefined,
    webSearchEnabled: !isSensitiveScope.value && webSearchEnabled.value,
    conversationId: conversationId.value || undefined
  }
  let pushed = false
  let doneReceived = false
  let streamError = null
  try {
    await kbChatApi.askStream(
      askPayload,
      {
        onMeta: meta => {
          if (meta?.conversationId) {
            conversationId.value = meta.conversationId
            persistActiveConversation(meta.conversationId)
          }
          assistantMsg.traceId = meta?.traceId || assistantMsg.traceId
          assistantMsg.sources = meta?.sources || []
          if (meta?.provider) assistantMsg.provider = meta.provider
          if (meta?.model) assistantMsg.model = meta.model
          if (meta?.spaceName) assistantMsg.spaceName = meta.spaceName
          if (meta?.expandedKeywords) assistantMsg.expandedKeywords = meta.expandedKeywords
          if (meta?.parentChildApplied) assistantMsg.parentChildApplied = true
          if (meta?.rewrittenQuery) assistantMsg.rewrittenQuery = meta.rewrittenQuery
          if (meta?.graphTriples?.length) assistantMsg.graphTriples = meta.graphTriples
          if (meta?.presetName) assistantMsg.presetName = meta.presetName
          if (meta?.webSearchUsed) assistantMsg.webSearchUsed = true
          if (meta?.webSearchBlocked) {
            assistantMsg.webSearchBlocked = true
            assistantMsg.webSearchBlockReason = meta.webSearchBlockReason || ''
          }
          scrollToBottom()
        },
        onDelta: delta => {
          const piece = delta?.text || ''
          if (!piece) return
          if (!pushed) { messages.value.push(assistantMsg); pushed = true }
          streamingStarted.value = true
          assistantMsg.content += piece
          scrollToBottom()
        },
        onDone: done => {
          doneReceived = true
          if (!pushed) { messages.value.push(assistantMsg); pushed = true }
          streamingStarted.value = true
          if (done?.conversationId) {
            conversationId.value = done.conversationId
            persistActiveConversation(done.conversationId)
          }
          if (done?.traceId) assistantMsg.traceId = done.traceId
          if (done?.sources) assistantMsg.sources = done.sources
          if (done?.provider) assistantMsg.provider = done.provider
          if (done?.model) assistantMsg.model = done.model
          if (done?.spaceName) assistantMsg.spaceName = done.spaceName
          if (done?.expandedKeywords) assistantMsg.expandedKeywords = done.expandedKeywords
          if (done?.parentChildApplied) assistantMsg.parentChildApplied = true
          if (done?.rewrittenQuery) assistantMsg.rewrittenQuery = done.rewrittenQuery
          if (done?.graphTriples?.length) assistantMsg.graphTriples = done.graphTriples
          if (done?.presetName) assistantMsg.presetName = done.presetName
          if (done?.webSearchUsed) assistantMsg.webSearchUsed = true
          if (done?.webSearchBlocked) {
            assistantMsg.webSearchBlocked = true
            assistantMsg.webSearchBlockReason = done.webSearchBlockReason || ''
          }
          if (done?.answer && !assistantMsg.content) assistantMsg.content = done.answer
        },
        onError: err => {
          streamError = err?.message || '流式回答失败'
        }
      }
    )
    if (streamError) {
      streamingStarted.value = true
      if (!pushed) messages.value.push({ id: `e-${Date.now()}`, role: 'assistant', content: streamError, sources: [], isError: true })
      else { assistantMsg.content = assistantMsg.content || streamError; assistantMsg.isError = true }
    }
  } catch (error) {
    // Only fall back to synchronous /ask if the stream failed before delivering the reply
    if (!doneReceived && !(pushed && assistantMsg.content)) {
      try {
        const res = await kbChatApi.ask(askPayload)
        const payload = res.data || {}
        if (payload.conversationId) {
          conversationId.value = payload.conversationId
          persistActiveConversation(payload.conversationId)
        }
        streamingStarted.value = true
        messages.value.push({
          id: `a-${Date.now()}`,
          role: 'assistant',
          content: payload.answer || '',
          sources: payload.sources || [],
          traceId: payload.traceId,
          provider: payload.provider || '',
          model: payload.model || '',
          spaceName: payload.spaceName || '',
          expandedKeywords: payload.expandedKeywords || [],
          parentChildApplied: Boolean(payload.parentChildApplied),
          rewrittenQuery: payload.rewrittenQuery || '',
          graphTriples: payload.graphTriples || [],
          presetName: payload.presetName || '',
          webSearchUsed: Boolean(payload.webSearchUsed),
          webSearchBlocked: Boolean(payload.webSearchBlocked),
          webSearchBlockReason: payload.webSearchBlockReason || ''
        })
      } catch (fallbackErr) {
        streamingStarted.value = true
        messages.value.push({ id: `e-${Date.now()}`, role: 'assistant', content: fallbackErr?.message || error?.message || '回答失败，请稍后再试。', sources: [], isError: true })
      }
    }
  } finally {
    stopThinkingTimer()
    asking.value = false
    streamingStarted.value = false
    scrollToBottom()
  }
  await loadConversations()
}

const rateMessage = async (message, rating) => {
  try {
    await feedbackApi.submit({
      traceId: message.traceId,
      conversationId: conversationId.value,
      knowledgeBaseId: selectedKbId.value,
      rating,
      originalAnswer: message.content
    })
    message.feedbackRating = rating
    ElMessage.success('感谢您的反馈！')
  } catch (e) {
    ElMessage.error(e?.message || '提交反馈失败')
  }
}

const openDownFeedback = (message, index) => {
  const prevUser = [...messages.value.slice(0, index)].reverse().find(m => m.role === 'user')
  downForm.value = {
    messageRef: message,
    traceId: message.traceId,
    question: prevUser?.content || '',
    originalAnswer: message.content,
    category: 'inaccurate',
    correction: ''
  }
  downFeedbackVisible.value = true
}

const submitDownFeedback = async () => {
  submittingFb.value = true
  try {
    await feedbackApi.submit({
      traceId: downForm.value.traceId,
      conversationId: conversationId.value,
      knowledgeBaseId: selectedKbId.value,
      rating: 'down',
      category: downForm.value.category,
      question: downForm.value.question,
      originalAnswer: downForm.value.originalAnswer,
      correction: downForm.value.correction
    })
    if (downForm.value.messageRef) downForm.value.messageRef.feedbackRating = 'down'
    downFeedbackVisible.value = false
    ElMessage.success('纠偏反馈已登记，管理员审核后可一键沉淀为 FAQ')
  } finally { submittingFb.value = false }
}

const openConversation = async (item, { silent = false } = {}) => {
  try {
    const res = await kbChatApi.messages(item.id)
    const rows = res.data || []
    if (!rows.length) {
      newConversation()
      return
    }
    conversationId.value = item.id
    persistActiveConversation(item.id)
    if (item.knowledgeBaseId && (item.knowledgeBaseId === '__ALL__' || kbs.value.some(k => k.id === item.knowledgeBaseId))) {
      selectedKbId.value = item.knowledgeBaseId
    }
    messages.value = rows
    scrollToBottom()
  } catch (e) {
    if (!silent) ElMessage.error(e?.message || '加载对话失败')
  }
}

const removeConversation = async item => {
  try {
    await ElMessageBox.confirm(`删除对话“${item.title || '新对话'}”？`, '删除对话', { type: 'warning' })
    await kbChatApi.remove(item.id)
    if (conversationId.value === item.id) newConversation()
    await loadConversations()
  } catch (_) { /* cancelled */ }
}

const openSource = source => {
  if (source?.documentId) router.push(`/editor/${source.documentId}`)
}

const openCitationDrawer = async (source, message, msgIndex) => {
  if (!source) return
  const prevUser = [...messages.value.slice(0, msgIndex)].reverse().find(m => m.role === 'user')
  citationHighlightTerms.value = extractHighlightTerms(
    message?.rewrittenQuery || prevUser?.content || '',
    message?.expandedKeywords || []
  )
  activeCitation.value = source
  citationDocFullText.value = ''
  citationDrawerVisible.value = true
  if (source.documentId) {
    loadingCitationDoc.value = true
    try {
      const res = await docApi.getDocDetail(source.documentId)
      const full = res?.data?.content || ''
      citationDocFullText.value = full.length > 6000 ? full.slice(0, 6000) + '\n…（仅预览前 6000 字）' : full
    } catch (_) {
      citationDocFullText.value = ''
    } finally {
      loadingCitationDoc.value = false
    }
  }
}

const openCitationByIndex = (message, msgIndex, citeIndex) => {
  const hit = (message?.sources || []).find(s => Number(s.index) === Number(citeIndex)) || message?.sources?.[citeIndex - 1]
  if (hit) openCitationDrawer(hit, message, msgIndex)
}

const shouldShowSources = message => {
  if (!message?.sources?.length || message.isError) return false
  const text = (message.content || '').trim()
  // 纯拒答/未查到时不再附加无关参考文档条
  if (text && /^(目前公司资料|暂未查到|在所选知识库中没有检索到|我无法给出答案|抱歉，目前没有)/.test(text) && !/\[\d+\]/.test(text)) {
    return false
  }
  return true
}
</script>

<style scoped>
.chat-layout {
  flex: 1;
  min-height: 0;
  width: 100%;
  height: 100%;
  display: flex;
  overflow: hidden;
  color: var(--smartdoc-text, #102a43);
}

/* 左侧常驻对话记录侧边栏 */
.chat-sidebar {
  width: 256px;
  flex: 0 0 256px;
  height: 100%;
  display: flex;
  flex-direction: column;
  background: rgba(255, 255, 255, 0.92);
  border-right: 1px solid var(--smartdoc-border, #d5e8f2);
  padding: 14px 12px 12px;
  box-sizing: border-box;
  transition: width 0.2s ease, flex-basis 0.2s ease, padding 0.2s ease, opacity 0.18s ease;
  overflow: hidden;
}
.chat-sidebar.collapsed {
  width: 0;
  flex-basis: 0;
  padding-left: 0;
  padding-right: 0;
  border-right-width: 0;
  opacity: 0;
  pointer-events: none;
}
.fixed-brand-btn {
  position: fixed;
  top: 8px;
  left: 12px;
  z-index: 40;
  height: 38px;
  display: inline-flex;
  align-items: center;
  gap: 9px;
  padding: 4px 12px 4px 5px;
  border: 1px solid rgba(227, 238, 244, 0.72);
  border-radius: 11px;
  background: rgba(255, 255, 255, 0.92);
  backdrop-filter: blur(10px);
  color: #102a43;
  font: inherit;
  font-size: 15px;
  font-weight: 700;
  cursor: pointer;
  box-shadow: 0 3px 10px rgba(14, 116, 184, 0.06);
  transition: background 0.16s ease, border-color 0.16s ease;
}
.fixed-brand-btn:hover {
  background: #e9f5fc;
  border-color: #9eb6c7;
}
.sb-header {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  min-height: 38px;
  gap: 8px;
  margin-bottom: 12px;
}
.sb-logo {
  width: 30px;
  height: 30px;
  border-radius: 9px;
  display: grid;
  place-items: center;
  background: #ffffff;
  border: 1px solid rgba(14, 116, 184, .24);
  box-shadow: 0 3px 8px rgba(14, 116, 184, .10);
  overflow: hidden;
}
.brand-logo-img,
.welcome-logo-img,
.avatar-logo-img {
  width: 100%;
  height: 100%;
  object-fit: contain;
  display: block;
}
.hint-logo-img {
  width: 22px;
  height: 22px;
  border-radius: 6px;
  object-fit: contain;
  display: block;
}
.sb-icon-btn {
  width: 30px;
  height: 30px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: #526a7e;
  display: grid;
  place-items: center;
  cursor: pointer;
}
.sb-icon-btn:hover { background: #e9f5fc; color: #1d3b55; }
.sb-new-chat-btn {
  width: 100%;
  height: 38px;
  margin-bottom: 14px;
  border: 1px solid #d5e8f2;
  border-radius: 10px;
  background: #f6fafc;
  color: #1d3b55;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  font: inherit;
  font-size: 13.5px;
  font-weight: 600;
  cursor: pointer;
  transition: background 0.16s ease, border-color 0.16s ease;
}
.sb-new-chat-btn:hover { background: #e1f2fa; border-color: #8299ab; }
.sb-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 6px 8px;
  font-size: 11.5px;
  font-weight: 700;
  color: #8299ab;
  letter-spacing: 0.04em;
}
.sb-refresh-btn {
  border: 0;
  background: transparent;
  color: #8299ab;
  cursor: pointer;
  padding: 2px 4px;
  border-radius: 6px;
}
.sb-refresh-btn:hover { background: #e9f5fc; color: #1d3b55; }
.sb-history-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding-right: 2px;
}
.sb-history-empty {
  padding: 24px 10px;
  text-align: center;
  color: #8299ab;
  font-size: 12px;
  line-height: 1.6;
}
.sb-history-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 10px;
  border-radius: 9px;
  border: 1px solid transparent;
  cursor: pointer;
  color: #1d3b55;
  transition: background 0.15s ease, border-color 0.15s ease;
}
.sb-history-item:hover { background: #e9f5fc; }
.sb-history-item.active {
  background: #e1f2fa;
  border-color: #9ed6ea;
  color: #102a43;
}
.sb-item-icon { flex: 0 0 auto; color: #526a7e; font-size: 15px; }
.sb-item-body { flex: 1; min-width: 0; }
.sb-item-title {
  font-size: 13px;
  font-weight: 500;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.sb-history-item.active .sb-item-title { font-weight: 600; }
.sb-item-time { font-size: 10.5px; color: #8299ab; margin-top: 2px; }
.sb-item-del {
  flex: 0 0 auto;
  width: 24px;
  height: 24px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: #8299ab;
  display: grid;
  place-items: center;
  opacity: 0;
  cursor: pointer;
  transition: opacity 0.15s ease, color 0.15s ease, background 0.15s ease;
}
.sb-history-item:hover .sb-item-del,
.sb-history-item.active .sb-item-del { opacity: 1; }
.sb-item-del:hover { background: #f7e7e5; color: #c4544c; }

.sb-footer {
  flex: 0 0 auto;
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px solid #e1f2fa;
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 4px;
}
.sb-quick-link {
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: #3a546c;
  padding: 6px 2px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
  font: inherit;
  font-size: 11px;
  cursor: pointer;
}
.sb-quick-link:hover { background: #e9f5fc; color: #1d3b55; }

/* 右侧主对话列：严格 100% 高度，上方滚动 + 底部固定输入 */
.chat-main {
  flex: 1;
  min-width: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  position: relative;
}
.wb-topbar {
  flex: 0 0 auto;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  padding: 10px 22px;
  min-height: 54px;
  border-bottom: 1px solid rgba(227, 238, 244, 0.55);
  background: rgba(248, 246, 241, 0.72);
  backdrop-filter: blur(8px);
  box-sizing: border-box;
  transition: padding-left 0.2s ease;
}
.wb-topbar--with-brand {
  padding-left: 162px;
}
.wb-top-left { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; min-width: 0; }
.wb-top-center {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  max-width: 340px;
}
.conv-title-text {
  font-size: 13.5px;
  color: #102a43;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.memory-pill {
  flex: 0 0 auto;
  padding: 2px 8px;
  border-radius: 999px;
  background: #e9f5fc;
  color: #0b5e96;
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
}
.space-switcher {
  display: inline-flex; align-items: center; gap: 6px; padding: 2px 9px;
  border: 1px solid #d5e8f2; border-radius: 10px; background: rgba(255, 255, 255, .86); color: #3a546c; font-size: 13px;
}
.space-select { width: 162px; }
.space-select :deep(.el-input__wrapper),
.space-select :deep(.el-select__wrapper),
.space-select :deep(.el-select__wrapper.is-focused),
.space-select :deep(.el-select__wrapper:hover) {
  box-shadow: none !important;
  border: 0 !important;
  background: transparent !important;
  padding: 0 4px !important;
  min-height: 26px;
}
.wb-top-actions { display: flex; gap: 8px; flex-shrink: 0; }
.ghost-link {
  display: inline-flex; align-items: center; gap: 6px; padding: 7px 11px;
  border: 0; border-radius: 10px; background: transparent; color: #3a546c;
  font: inherit; font-size: 13px; cursor: pointer; white-space: nowrap;
}
.ghost-link:hover { background: rgba(255, 255, 255, .82); color: var(--smartdoc-primary-active, #3a546c); }

/* 上方独立滚动区域（绝不出现横向滚动条） */
.wb-scroll-area {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  padding: 22px 24px 24px;
  box-sizing: border-box;
}
.chat-main:not(.chat-main--docked) .wb-scroll-area {
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  padding-bottom: 18px;
}
.welcome-center {
  width: 100%;
  display: flex;
  justify-content: center;
}
.welcome { text-align: center; margin: 0 auto; max-width: 760px; }
.welcome-mark {
  width: 60px; height: 60px; margin: 0 auto 18px; display: grid; place-items: center;
  border: 1px solid rgba(14, 116, 184, .25); border-radius: 18px;
  background: #ffffff; box-shadow: 0 12px 32px rgba(14, 116, 184, .12);
  overflow: hidden; padding: 3px; box-sizing: border-box;
}
.welcome h1 { margin: 0; color: #102a43; font-size: clamp(22px, 2.5vw, 34px); letter-spacing: .02em; }
.welcome p { margin: 12px 0 0; color: #526a7e; font-size: 14px; line-height: 1.6; }

.chat-stream-wrap {
  max-width: 880px;
  width: 100%;
  margin: 0 auto;
  box-sizing: border-box;
}
.typing-ready-hint {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  margin-top: 18vh;
  color: #526a7e;
  font-size: 14px;
}

.message-list {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 22px;
  padding-bottom: 12px;
}
.message-row {
  display: flex;
  gap: 12px;
  align-items: flex-start;
  width: 100%;
  min-width: 0;
}
.message-row.user { justify-content: flex-end; }
.user-bubble-wrap {
  max-width: 78%;
  display: flex;
  justify-content: flex-end;
}
.user-bubble {
  padding: 12px 16px;
  border-radius: 18px 18px 4px 18px;
  background: #e1f2fa;
  border: 1px solid #cce6f4;
  color: #102a43;
  font-size: 14.5px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
  overflow-wrap: anywhere;
  box-shadow: 0 4px 14px rgba(14, 116, 184, 0.06);
}
.message-avatar {
  flex: 0 0 34px; width: 34px; height: 34px; border-radius: 11px;
  display: grid; place-items: center; background: #ffffff;
  border: 1px solid rgba(14, 116, 184, .22);
  box-shadow: 0 3px 10px rgba(14, 116, 184, .08);
  overflow: hidden; padding: 2px; box-sizing: border-box;
}
.message-main { min-width: 0; flex: 1; max-width: calc(100% - 46px); }
.message-role { margin: 2px 0 6px; font-size: 12px; color: #8299ab; font-weight: 600; }
.message-content {
  padding: 14px 18px;
  border: 1px solid rgba(227, 238, 244, .78);
  border-radius: 14px;
  background: rgba(255, 255, 255, .92);
  white-space: pre-wrap;
  word-break: break-word;
  overflow-wrap: anywhere;
  font-size: 14.5px;
  line-height: 1.85;
  box-shadow: 0 6px 20px rgba(14, 116, 184, .05);
}
.message-content--error {
  border-color: #e6c7c3;
  background: #fdf6f5;
  color: #8f3a34;
}
.source-list {
  display: grid;
  gap: 8px;
  margin-top: 10px;
  width: 100%;
  min-width: 0;
}
.source-card {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  width: 100%;
  max-width: 100%;
  min-width: 0;
  overflow: hidden;
  padding: 9px 12px;
  border: 1px solid var(--smartdoc-border, #d5e8f2);
  border-radius: 11px;
  background: rgba(255, 255, 255, .78);
  color: #3a546c;
  text-align: left;
  font: inherit;
  cursor: pointer;
  box-sizing: border-box;
}
.source-card:hover { border-color: #9eb6c7; background: #f6fafc; }
.source-index { flex: 0 0 auto; color: #526a7e; font-weight: 700; font-size: 12px; }
.source-main { flex: 1; min-width: 0; overflow: hidden; }
.source-main strong, .source-main small { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.source-main strong { font-size: 12.5px; }
.source-main small { margin-top: 3px; color: #8299ab; font-size: 12px; }
.source-view-icon { flex: 0 0 auto; color: #8299ab; margin-top: 2px; }
.parent-section-tag { font-style: normal; font-weight: 500; color: #526a7e; }
.source-chips-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 10px;
}
.source-chips-label {
  font-size: 12px;
  color: #8299ab;
  margin-right: 2px;
}
.source-chip-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 280px;
  padding: 4px 10px;
  border: 1px solid #e3eef4;
  border-radius: 999px;
  background: rgba(255, 255, 255, .86);
  color: #1d3b55;
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}
.source-chip-btn span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.source-chip-btn:hover { border-color: #9eb6c7; background: #e9f5fc; }
.trace-bar { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; margin-top: 7px; }
.trace-bar--clean { justify-content: flex-end; margin-top: 6px; }
.trace-meta-pills { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.meta-chip { padding: 2px 7px; border-radius: 6px; font-size: 11px; background: #e9f5fc; color: #3a546c; }
.space-chip { background: #e8eff6; color: #466280; }
.local-chip { background: #f3eae6; color: #8c5548; }
.faq-chip { background: #fdf3dc; color: #8c5e0a; font-weight: 600; }
.kw-chip { background: #f2f1e8; color: #746d4c; }
.rw-chip { background: #ece8f5; color: #5b4c80; }
.graph-chip { background: #e1f2fa; color: #0d4772; }
.inline-cite-btn {
  display: inline-flex; align-items: center; padding: 0 5px; margin: 0 2px;
  border: 1px solid #cce6f4; border-radius: 5px; background: #e9f5fc; color: #0b5e96;
  font: inherit; font-size: 11px; font-weight: 700; cursor: pointer; vertical-align: baseline;
}
.inline-cite-btn:hover { background: #e1f2fa; }
.answer-strong { font-weight: 650; color: #0c3559; }
.answer-code {
  padding: 1px 6px; border-radius: 5px; background: #e9f5fc; color: #0b5e96;
  font-size: 0.92em; font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
}
.cite-drawer { display: flex; flex-direction: column; gap: 16px; }
.cite-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; padding-bottom: 12px; border-bottom: 1px solid #e3eef4; }
.cite-header h3 { margin: 0 0 6px; font-size: 16px; color: #102a43; }
.cite-meta-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.cite-score { font-size: 12px; color: #526a7e; }
.cite-section-title { font-size: 12px; font-weight: 700; color: #3a546c; margin-bottom: 6px; }
.cite-text-box { padding: 12px 14px; border-radius: 10px; background: #f8faf6; border: 1px solid #e1f2fa; white-space: pre-wrap; word-break: break-word; font-size: 13px; line-height: 1.75; color: #1d3b55; }
.cite-text-box--parent { background: #e9f5fc; }
.cite-text-box--doc { max-height: 360px; overflow-y: auto; background: #ffffff; }
.cite-mark { background: #fff0a8; color: #3a3109; padding: 1px 2px; border-radius: 3px; }
.trace-line { color: #8299ab; font-size: 11px; }
.fb-actions { display: inline-flex; gap: 6px; }
.fb-btn { border: 1px solid #d5e8f2; border-radius: 8px; background: rgba(255, 255, 255, .8); color: #3a546c; font: inherit; font-size: 11px; padding: 3px 8px; cursor: pointer; }
.fb-btn:hover, .fb-btn.active { border-color: #526a7e; background: #e9f5fc; color: #1d3b55; }
.avatar-thinking { animation: avatarBreath 1.6s ease-in-out infinite; }
@keyframes avatarBreath {
  0%, 100% { box-shadow: 0 0 0 0 rgba(14, 116, 184, 0.28); }
  50% { box-shadow: 0 0 0 6px rgba(14, 116, 184, 0); }
}
.thinking-card {
  padding: 14px 16px;
  border-radius: 14px;
  border: 1px solid #e3eef4;
  background: rgba(255, 255, 255, 0.94);
  box-shadow: 0 6px 18px rgba(14, 116, 184, 0.06);
}
.thinking-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13.5px;
  color: #1d3b55;
  font-weight: 500;
}
.thinking-spinner {
  width: 15px;
  height: 15px;
  border-radius: 50%;
  border: 2px solid #cce6f4;
  border-top-color: #3a546c;
  animation: spinRing 0.75s linear infinite;
  flex-shrink: 0;
}
@keyframes spinRing { to { transform: rotate(360deg); } }
.thinking-dots { display: inline-flex; align-items: center; gap: 4px; margin-left: 2px; }
.thinking-dots i {
  width: 5px; height: 5px; border-radius: 50%; background: #3a546c;
  animation: waveDot 1.05s cubic-bezier(.45, .05, .55, .95) infinite;
}
.thinking-dots i:nth-child(2) { animation-delay: .16s; }
.thinking-dots i:nth-child(3) { animation-delay: .32s; }
@keyframes waveDot {
  0%, 80%, 100% { opacity: .32; transform: translateY(0) scale(.85); }
  40% { opacity: 1; transform: translateY(-4px) scale(1.15); }
}
.thinking-timer {
  margin-left: auto;
  font-size: 11.5px;
  color: #8299ab;
  font-variant-numeric: tabular-nums;
}
.thinking-skeleton {
  margin-top: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.sk-line {
  display: block;
  height: 9px;
  border-radius: 6px;
  background: linear-gradient(90deg, #e9f5fc 25%, #e1f2fa 50%, #e9f5fc 75%);
  background-size: 200% 100%;
  animation: shimmerWave 1.35s ease-in-out infinite;
}
.sk-1 { width: 88%; }
.sk-2 { width: 72%; animation-delay: .12s; }
.sk-3 { width: 46%; animation-delay: .24s; }
@keyframes shimmerWave {
  0% { background-position: 200% 0; }
  100% { background-position: -200% 0; }
}

/* 底部输入容器：初始居中偏下；一旦输入/对话即固定在最下方 */
.composer-dock {
  flex: 0 0 auto;
  position: relative;
  width: 100%;
  padding: 10px 24px 16px;
  box-sizing: border-box;
  transition: padding 0.2s ease, background 0.2s ease;
}
.chat-main:not(.chat-main--docked) .composer-dock {
  flex: 1 0 auto;
  padding-top: 8px;
}
.composer-dock--pinned {
  background: linear-gradient(180deg, rgba(246, 243, 238, 0) 0%, rgba(246, 243, 238, 0.92) 22%, rgba(246, 243, 238, 0.98) 100%);
  padding-top: 8px;
  padding-bottom: 14px;
}
.scroll-bottom-btn {
  position: absolute;
  left: 50%;
  top: -36px;
  transform: translateX(-50%);
  width: 34px;
  height: 34px;
  border-radius: 50%;
  border: 1px solid #d5e8f2;
  background: rgba(255, 255, 255, 0.96);
  color: #3a546c;
  display: grid;
  place-items: center;
  box-shadow: 0 6px 18px rgba(14, 116, 184, 0.16);
  cursor: pointer;
  z-index: 10;
}
.scroll-bottom-btn:hover { background: #e9f5fc; transform: translateX(-50%) translateY(-1px); }

.composer-block { width: min(880px, 100%); margin: 0 auto; }
.composer {
  background: #ffffff;
  border: 1px solid #e3eef4;
  border-radius: 18px;
  box-shadow: 0 6px 24px rgba(14, 116, 184, .06), 0 1px 3px rgba(14, 116, 184, .03);
  overflow: hidden;
  transition: border-color .18s ease, box-shadow .18s ease;
}
.composer:focus-within {
  border-color: #d5e8f2;
  box-shadow: 0 8px 28px rgba(14, 116, 184, .09), 0 1px 4px rgba(14, 116, 184, .04);
}
.composer :deep(.el-textarea__inner),
.composer :deep(.el-textarea__inner:hover),
.composer :deep(.el-textarea__inner:focus),
.composer :deep(.el-textarea__inner:focus-visible) {
  border: 0 !important;
  outline: none !important;
  box-shadow: none !important;
  background: transparent !important;
  min-height: 54px !important;
  padding: 14px 18px 8px !important;
  font-size: 14.5px;
  line-height: 1.65;
  color: #102a43;
  resize: none;
}
.composer :deep(.el-textarea__inner::placeholder) { color: #8299ab; }
.composer-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 10px; padding: 6px 12px 10px 14px; flex-wrap: wrap; }
.composer-left, .composer-right { display: flex; align-items: center; gap: 7px; min-width: 0; flex-wrap: wrap; }
.mode-pill { display: inline-flex; align-items: center; gap: 5px; padding: 5px 10px; border: 1px solid #e1f2fa; border-radius: 9px; background: #e9f5fc; color: #3a546c; font: inherit; font-size: 12px; font-weight: 600; white-space: nowrap; }
.mode-pill--clickable { cursor: pointer; transition: background .15s ease, border-color .15s ease; }
.mode-pill--clickable:hover { background: #e1f2fa; border-color: #9eb6c7; }
.mode-pill--clickable.general { background: #eef2f8; border-color: #d2deee; color: #3c5c85; }
.mode-caret { font-size: 11px; opacity: .75; }
.mode-menu { display: flex; flex-direction: column; gap: 4px; }
.mode-menu-item {
  display: flex; align-items: center; justify-content: space-between; gap: 10px;
  width: 100%; padding: 8px 10px; border: 0; border-radius: 8px; background: transparent;
  text-align: left; font: inherit; cursor: pointer; color: #102a43;
}
.mode-menu-item:hover { background: #e9f5fc; }
.mode-menu-item.active { background: #e1f2fa; color: #0d4772; }
.mode-menu-item strong { display: block; font-size: 13px; }
.mode-menu-item small { display: block; font-size: 11px; color: #526a7e; margin-top: 2px; }
.mode-menu-divider { height: 1px; background: #e1f2fa; margin: 4px 0; }
.mention-chips-bar { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding: 10px 16px 0; }
.mention-bar-label { font-size: 11px; color: #526a7e; }
.mention-trigger-btn {
  padding: 5px 9px; border: 1px solid #cce6f4; border-radius: 8px; background: #f6fafc;
  color: #3a546c; font: inherit; font-size: 12px; font-weight: 600; cursor: pointer; white-space: nowrap;
}
.mention-trigger-btn:hover { background: #e1f2fa; }
.mention-pop-title { font-size: 12px; font-weight: 700; color: #1d3b55; margin-bottom: 8px; }
.mention-pop-empty { font-size: 12px; color: #8299ab; padding: 12px 0; text-align: center; }
.mention-doc-list { max-height: 220px; overflow-y: auto; display: flex; flex-direction: column; gap: 4px; }
.mention-doc-item {
  display: flex; justify-content: space-between; align-items: center; gap: 8px; width: 100%;
  padding: 7px 10px; border: 1px solid transparent; border-radius: 7px; background: #f8faf7;
  color: #1d3b55; font: inherit; font-size: 12px; text-align: left; cursor: pointer;
}
.mention-doc-item:hover { background: #e9f5fc; }
.mention-doc-item.selected { border-color: #8299ab; background: #e1f2fa; color: #0d4772; font-weight: 600; }
.kb-select { width: 150px; }
.kb-select :deep(.el-input__wrapper),
.kb-select :deep(.el-select__wrapper),
.kb-select :deep(.el-select__wrapper.is-focused),
.kb-select :deep(.el-select__wrapper.is-hovering),
.kb-select :deep(.el-select__wrapper:hover) {
  box-shadow: none !important;
  border: 0 !important;
  outline: none !important;
  background: transparent !important;
  padding: 0 6px !important;
  min-height: 28px;
}
.kb-select :deep(.el-select__selection),
.kb-select :deep(.el-select__input) {
  border: 0 !important;
  outline: none !important;
  box-shadow: none !important;
  background: transparent !important;
}
.kb-select :deep(.el-select__placeholder), .kb-select :deep(.el-select__selected-item) { font-size: 13px; color: #3a546c; }
.sensitivity-tag { padding: 3px 7px; border-radius: 6px; font-size: 10px; background: #e1f2fa; color: #3a546c; white-space: nowrap; }
.sensitivity-tag.SENSITIVE, .sensitivity-tag.RESTRICTED { background: #f4e7e2; color: #9b5c4f; }
.preset-gear-btn { border: 0; background: transparent; cursor: pointer; font-size: 13px; padding: 0 2px; line-height: 1; }
.web-toggle-btn {
  padding: 4px 9px; border: 1px solid #cce6f4; border-radius: 8px; background: #f7faf6;
  color: #3a546c; font: inherit; font-size: 11.5px; cursor: pointer; white-space: nowrap;
}
.web-toggle-btn.on { border-color: #0b5e96; background: #e1f2fa; color: #0d4772; font-weight: 600; }
.web-toggle-btn.locked { border-color: #e4ccc5; background: #f8ece8; color: #9c5a4d; cursor: not-allowed; }
.route-hint { font-size: 12px; color: #8299ab; white-space: nowrap; }
.send-button { width: 34px; height: 34px; border: 0; border-radius: 50%; display: grid; place-items: center; background: #3a546c; color: #fff; cursor: pointer; box-shadow: 0 5px 12px rgba(14, 116, 184, .22); }
.send-button:disabled { opacity: .42; cursor: default; box-shadow: none; }
.composer-hint { margin: 7px 0 0; text-align: center; color: #8299ab; font-size: 11px; }

@media (max-width: 820px) {
  .wb-top-center { display: none; }
  .wb-topbar { padding: 10px 14px; }
  .wb-scroll-area { padding: 14px 14px 18px; }
  .composer-dock { padding: 8px 12px 12px; }
  .kb-select { width: 130px; }
  .route-hint { display: none; }
}
</style>
