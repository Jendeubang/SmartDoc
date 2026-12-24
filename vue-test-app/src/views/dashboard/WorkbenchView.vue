<template>
  <AppShell active="workbench" bare>
    <div class="workbench" :class="{ 'workbench--empty': !messages.length }">
      <div class="wb-topbar">
        <button class="ghost-link" type="button" @click="newConversation"><el-icon><EditPen /></el-icon>新对话</button>
        <div class="wb-top-actions">
          <button class="ghost-link" type="button" @click="openHistory"><el-icon><Clock /></el-icon>历史对话</button>
        </div>
      </div>

      <div ref="scrollRef" class="wb-body">
        <section v-if="!messages.length" class="welcome">
          <div class="welcome-mark"><el-icon><Collection /></el-icon></div>
          <h1>你好，我是企业知识助手，让知识触手可及</h1>
          <p>选择一个知识库，直接提问即可获得带来源的回答。</p>
        </section>

        <section v-else class="message-list" aria-live="polite">
          <div v-for="(message, index) in messages" :key="message.id || index" class="message-row" :class="message.role">
            <div class="message-avatar">
              <el-icon v-if="message.role === 'assistant'"><Collection /></el-icon>
              <span v-else>{{ userInitial }}</span>
            </div>
            <div class="message-main">
              <div class="message-role">{{ message.role === 'assistant' ? '知识助手' : '你' }}</div>
              <div class="message-content">{{ message.content }}</div>
              <div v-if="message.sources?.length" class="source-list">
                <button v-for="source in message.sources" :key="`${message.id || index}-${source.segmentId || source.index}`" type="button" class="source-card" @click="openSource(source)">
                  <span class="source-index">[{{ source.index }}]</span>
                  <span class="source-main"><strong>{{ source.title || '文档' }}</strong><small>{{ source.snippet }}</small></span>
                  <el-icon><TopRight /></el-icon>
                </button>
              </div>
              <div v-if="message.traceId" class="trace-line">链路 {{ String(message.traceId).slice(0, 8) }}</div>
            </div>
          </div>
          <div v-if="asking" class="message-row assistant">
            <div class="message-avatar"><el-icon><Collection /></el-icon></div>
            <div class="message-main"><div class="thinking"><i></i><i></i><i></i><span>正在检索知识库并组织回答…</span></div></div>
          </div>
        </section>

        <div class="composer-block">
          <div class="composer">
            <el-input
              v-model="question"
              type="textarea"
              :rows="3"
              resize="none"
              maxlength="8000"
              placeholder="输入问题，向当前知识库提问..."
              @keydown="onComposerKeydown"
            />
            <div class="composer-toolbar">
              <div class="composer-left">
                <span class="mode-pill"><el-icon><ChatDotRound /></el-icon>知识库问答</span>
                <el-select v-model="selectedKbId" filterable placeholder="选择知识库" :loading="loadingKbs" class="kb-select" @change="onKbChanged">
                  <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
                </el-select>
                <span v-if="selectedKb" class="sensitivity-tag" :class="selectedKb.sensitivityLevel">{{ levelLabel(selectedKb.sensitivityLevel) }}</span>
              </div>
              <div class="composer-right">
                <span class="route-hint">{{ selectedKb ? routeHint(selectedKb.sensitivityLevel) : '智能问答' }}</span>
                <button type="button" class="send-button" :disabled="asking || !question.trim()" aria-label="发送问题" @click="send">
                  <el-icon v-if="!asking"><Top /></el-icon><el-icon v-else class="is-loading"><Loading /></el-icon>
                </button>
              </div>
            </div>
          </div>
          <p class="composer-hint">回答仅基于你有权访问且已发布、在有效期内的文档。提示：Enter 发送，Shift+Enter 换行。</p>
        </div>
      </div>
    </div>

    <el-drawer v-model="historyVisible" title="历史对话" size="380px" class="history-drawer">
      <div v-if="!conversations.length" class="history-empty">暂无历史对话</div>
      <button v-for="item in conversations" :key="item.id" type="button" class="history-item" :class="{ active: item.id === conversationId }" @click="openConversation(item)">
        <span><strong>{{ item.title || '新对话' }}</strong><small>{{ item.updatedAt ? new Date(item.updatedAt).toLocaleString() : '' }}</small></span>
        <el-icon @click.stop="removeConversation(item)"><Delete /></el-icon>
      </button>
    </el-drawer>
  </AppShell>
</template>

<script setup>
import { computed, nextTick, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { kbApi, kbChatApi } from '../../api/knowledge'

const router = useRouter()
const kbs = ref([])
const selectedKbId = ref('')
const messages = ref([])
const conversations = ref([])
const conversationId = ref('')
const question = ref('')
const loadingKbs = ref(true)
const asking = ref(false)
const historyVisible = ref(false)
const scrollRef = ref(null)

const selectedKb = computed(() => kbs.value.find(kb => kb.id === selectedKbId.value))
const userInitial = ref('U')

const labels = { PUBLIC: '公开', INTERNAL: '内部', SENSITIVE: '敏感', RESTRICTED: '机密' }
const levelLabel = level => labels[level] || level || '内部'
const routeHint = level => (['SENSITIVE', 'RESTRICTED'].includes(level) ? '本地模型' : '按策略路由')

onMounted(async () => {
  const uid = localStorage.getItem('userId') || ''
  if (uid) userInitial.value = uid.slice(-1)
  try {
    const res = await kbApi.list()
    kbs.value = res.data || []
    const preferred = localStorage.getItem('smartdoc_last_kb')
    selectedKbId.value = kbs.value.some(kb => kb.id === preferred) ? preferred : (kbs.value.find(kb => kb.id === 'default')?.id || kbs.value[0]?.id || '')
  } finally {
    loadingKbs.value = false
  }
  loadConversations()
})

const loadConversations = async () => {
  try {
    const res = await kbChatApi.conversations()
    conversations.value = res.data || []
  } catch (_) { conversations.value = [] }
}

const newConversation = () => {
  conversationId.value = ''
  messages.value = []
  question.value = ''
  historyVisible.value = false
  nextTick(() => scrollRef.value?.scrollTo?.({ top: 0 }))
}

const onKbChanged = () => {
  localStorage.setItem('smartdoc_last_kb', selectedKbId.value || '')
  if (messages.value.length) newConversation()
}

const onComposerKeydown = event => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault()
    send()
  }
}

const scrollToBottom = async () => {
  await nextTick()
  if (scrollRef.value) scrollRef.value.scrollTop = scrollRef.value.scrollHeight
}

const send = async () => {
  const text = question.value.trim()
  if (!text || asking.value) return
  if (!selectedKbId.value) { ElMessage.warning('请先选择知识库'); return }
  messages.value.push({ id: `u-${Date.now()}`, role: 'user', content: text })
  question.value = ''
  asking.value = true
  scrollToBottom()
  try {
    const res = await kbChatApi.ask({ question: text, knowledgeBaseId: selectedKbId.value, conversationId: conversationId.value || undefined })
    const payload = res.data || {}
    conversationId.value = payload.conversationId || conversationId.value
    messages.value.push({
      id: `a-${Date.now()}`,
      role: 'assistant',
      content: payload.answer || '',
      sources: payload.sources || [],
      traceId: payload.traceId
    })
    loadConversations()
  } catch (error) {
    messages.value.push({ id: `e-${Date.now()}`, role: 'assistant', content: error?.message || '回答失败，请稍后再试。', sources: [], isError: true })
  } finally {
    asking.value = false
    scrollToBottom()
  }
}

const openHistory = async () => {
  await loadConversations()
  historyVisible.value = true
}

const openConversation = async item => {
  try {
    const res = await kbChatApi.messages(item.id)
    conversationId.value = item.id
    selectedKbId.value = item.knowledgeBaseId || selectedKbId.value
    messages.value = res.data || []
    historyVisible.value = false
    scrollToBottom()
  } catch (e) { ElMessage.error(e?.message || '加载对话失败') }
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
</script>

<style scoped>
.workbench {
  height: 100%;
  display: flex;
  flex-direction: column;
  color: var(--smartdoc-text, #344038);
}
.wb-topbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 18px 24px 4px 150px;
  min-height: 56px;
  box-sizing: border-box;
}
.wb-top-actions { display: flex; gap: 8px; }
.ghost-link {
  display: inline-flex; align-items: center; gap: 6px; padding: 8px 12px;
  border: 0; border-radius: 10px; background: transparent; color: #65756a;
  font: inherit; font-size: 13px; cursor: pointer;
}
.ghost-link:hover { background: rgba(255, 253, 249, .72); color: var(--smartdoc-primary-active, #526b58); }
.wb-body { flex: 1; min-height: 0; overflow-y: auto; padding: 20px 24px 28px; box-sizing: border-box; }
.workbench--empty .wb-body { display: flex; flex-direction: column; justify-content: center; }
.welcome { text-align: center; margin: 0 auto 26px; max-width: 940px; }
.welcome-mark {
  width: 54px; height: 54px; margin: 0 auto 20px; display: grid; place-items: center;
  border: 1px solid rgba(126, 151, 128, .28); border-radius: 17px; color: #5f7862;
  background: rgba(255, 253, 249, .72); font-size: 25px; box-shadow: 0 12px 35px rgba(103, 121, 104, .1);
}
.welcome h1 { margin: 0; color: #2f3b33; font-size: clamp(24px, 2.6vw, 36px); letter-spacing: .02em; }
.welcome p { margin: 13px 0 0; color: #8b978d; font-size: 14px; }
.message-list { max-width: 900px; margin: 0 auto 24px; display: flex; flex-direction: column; gap: 22px; }
.message-row { display: flex; gap: 12px; align-items: flex-start; }
.message-avatar { flex: 0 0 34px; width: 34px; height: 34px; border-radius: 11px; display: grid; place-items: center; background: #eef3e7; color: #617b61; font-weight: 700; font-size: 13px; }
.message-row.user .message-avatar { background: #eee8f3; color: #78688b; }
.message-main { min-width: 0; flex: 1; }
.message-role { margin: 3px 0 7px; font-size: 12px; color: #95a096; }
.message-content { padding: 14px 16px; border: 1px solid rgba(206, 214, 199, .72); border-radius: 14px; background: rgba(255, 253, 249, .86); white-space: pre-wrap; overflow-wrap: anywhere; font-size: 14px; line-height: 1.8; box-shadow: 0 8px 24px rgba(107, 122, 105, .05); }
.message-row.user .message-content { background: rgba(239, 235, 244, .7); }
.source-list { display: grid; gap: 8px; margin-top: 10px; }
.source-card { display: flex; align-items: flex-start; gap: 9px; width: 100%; padding: 9px 12px; border: 1px solid var(--smartdoc-border, #dce2d8); border-radius: 11px; background: rgba(255, 253, 249, .7); color: #5a6a5e; text-align: left; font: inherit; cursor: pointer; }
.source-card:hover { border-color: #a6b8a3; background: #f8fbf4; }
.source-index { color: #7d937a; font-weight: 700; font-size: 12px; }
.source-main { flex: 1; min-width: 0; }
.source-main strong, .source-main small { display: block; }
.source-main strong { font-size: 12px; }
.source-main small { margin-top: 3px; color: #8c988d; font-size: 12px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.trace-line { margin-top: 6px; color: #a0aa9f; font-size: 11px; }
.thinking { display: flex; align-items: center; gap: 5px; color: #839183; font-size: 13px; padding: 8px 2px; }
.thinking i { width: 5px; height: 5px; border-radius: 50%; background: #82977e; animation: pulse 1.1s infinite ease-in-out; }
.thinking i:nth-child(2) { animation-delay: .15s; }.thinking i:nth-child(3) { animation-delay: .3s; }.thinking span { margin-left: 5px; }
@keyframes pulse { 0%, 100% { opacity: .3; transform: translateY(0); } 50% { opacity: 1; transform: translateY(-3px); } }
.composer-block { width: min(940px, 100%); margin: 0 auto; flex: 0 0 auto; }
.workbench--empty .composer-block { margin-top: 0; }
.composer { background: rgba(255, 253, 249, .97); border: 1px solid rgba(186, 200, 188, .8); border-radius: 15px; box-shadow: 0 14px 42px rgba(87, 105, 87, .11), 0 2px 5px rgba(87, 105, 87, .04); overflow: hidden; }
.composer :deep(.el-textarea__inner) { min-height: 94px !important; border: 0; box-shadow: none; background: transparent; padding: 19px 21px 8px; font-size: 15px; line-height: 1.7; color: #344038; resize: none; }
.composer :deep(.el-textarea__inner::placeholder) { color: #a5aea4; }
.composer-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 6px 13px 11px 15px; }
.composer-left, .composer-right { display: flex; align-items: center; gap: 8px; min-width: 0; }
.mode-pill { display: inline-flex; align-items: center; gap: 5px; padding: 6px 10px; border-radius: 9px; background: #f0f4ec; color: #60765f; font-size: 12px; white-space: nowrap; }
.kb-select { width: 175px; }
.kb-select :deep(.el-input__wrapper) { box-shadow: none; background: transparent; padding: 0 4px; }
.kb-select :deep(.el-select__placeholder), .kb-select :deep(.el-select__selected-item) { font-size: 13px; color: #56685a; }
.sensitivity-tag { padding: 3px 7px; border-radius: 6px; font-size: 10px; background: #eaf0e7; color: #5e775f; white-space: nowrap; }
.sensitivity-tag.SENSITIVE, .sensitivity-tag.RESTRICTED { background: #f4e7e2; color: #9b5c4f; }
.route-hint { font-size: 12px; color: #8b998d; white-space: nowrap; }
.send-button { width: 34px; height: 34px; border: 0; border-radius: 50%; display: grid; place-items: center; background: #5f7b62; color: #fff; cursor: pointer; box-shadow: 0 5px 12px rgba(83, 111, 86, .22); }
.send-button:disabled { opacity: .42; cursor: default; box-shadow: none; }
.composer-hint { margin: 10px 0 0; text-align: center; color: #9aa59a; font-size: 11px; }
.history-empty { padding: 40px 0; text-align: center; color: #98a096; font-size: 13px; }
.history-item { display: flex; justify-content: space-between; gap: 10px; width: 100%; margin-bottom: 8px; padding: 11px 12px; border: 1px solid #e2e8dd; border-radius: 10px; background: #fffdf9; color: #4f6053; text-align: left; font: inherit; cursor: pointer; }
.history-item:hover, .history-item.active { border-color: #9db29a; background: #f2f6ed; }
.history-item strong, .history-item small { display: block; }.history-item strong { font-size: 13px; }.history-item small { margin-top: 4px; font-size: 11px; color: #94a092; }
@media (max-width: 720px) {
  .wb-topbar { padding-left: 110px; }
  .composer-toolbar { align-items: flex-end; flex-wrap: wrap; }
  .kb-select { width: 130px; }
  .route-hint { display: none; }
  .wb-body { padding: 14px 14px 20px; }
}
</style>
