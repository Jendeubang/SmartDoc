<template>
  <AppShell active="chatCapture">
    <div class="capture-page">
      <el-tabs v-model="activeTab" class="capture-tabs" @tab-change="onTabChange">
        <!-- Tab 1: 日/周/月自动归档 -->
        <el-tab-pane label="日/周/月自动归档" name="archives">
          <section class="panel">
            <div class="section-title">群聊自动归档</div>
            <div class="filter-bar">
              <el-select v-model="archiveFilter.chatId" clearable placeholder="按群筛选" style="width:200px" @change="loadArchives">
                <el-option label="全部群聊" value="" />
                <el-option v-for="p in policies" :key="p.chatId" :label="p.groupName" :value="p.chatId" />
              </el-select>
              <el-select v-model="archiveFilter.periodType" placeholder="全部周期" style="width:150px" @change="loadArchives">
                <el-option label="全部周期" value="" />
                <el-option label="群聊日报" value="DAILY" />
                <el-option label="群聊周报" value="WEEKLY" />
                <el-option label="群聊月报" value="MONTHLY" />
              </el-select>
              <el-button type="success" plain :loading="refreshing" @click="refreshArchiveNow">
                立即刷新该群日/周/月归档
              </el-button>
              <el-button plain style="margin-left:auto" @click="openImportDialog">
                + 导入群聊记录
              </el-button>
            </div>

            <el-table v-loading="loadingArchives" :data="archives" style="width:100%" empty-text="暂无群聊归档，在企微群 @机器人 或点击右上角「导入群聊记录」即可自动生成日/周/月归档">
              <el-table-column label="归档层级" width="98">
                <template #default="{ row }">
                  <el-tag size="small" :type="periodTagType(row.periodType)" effect="light">
                    {{ periodLabelCn(row.periodType) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="periodLabel" label="时间周期" min-width="155" show-overflow-tooltip />
              <el-table-column label="群名称" min-width="155">
                <template #default="{ row }">
                  <div class="group-name-cell">
                    <span class="group-name-text" :title="`${row.groupName} (${row.chatId})`">{{ row.groupName }}</span>
                    <button v-if="admin" type="button" class="inline-rename-btn" title="设置真实群名称" @click.stop="quickRenameGroup(row)">
                      <el-icon><EditPen /></el-icon>
                    </button>
                  </div>
                </template>
              </el-table-column>
              <el-table-column prop="kbName" label="目标知识库" min-width="110" show-overflow-tooltip />
              <el-table-column label="覆盖消息" width="84" align="center">
                <template #default="{ row }">{{ row.messageCount ?? 0 }} 条</template>
              </el-table-column>
              <el-table-column label="解析状态" width="84" align="center">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.parseStatus === 'PARSED' ? 'success' : row.parseStatus === 'FAILED' ? 'danger' : 'warning'" effect="light">
                    {{ row.parseStatus === 'PARSED' ? '已解析' : row.parseStatus === 'FAILED' ? '失败' : '生成中' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="updatedAt" label="最后更新" width="152" show-overflow-tooltip />
              <el-table-column label="操作" width="88" align="center">
                <template #default="{ row }">
                  <el-button link type="success" @click="openArchiveDrawer(row)">查看归档</el-button>
                </template>
              </el-table-column>
            </el-table>
          </section>
        </el-tab-pane>

        <!-- Tab 2: 采集与水聊清洗日志（默认自动通过并沉淀） -->
        <el-tab-pane label="采集与自动沉淀" name="candidates">
          <section class="panel" style="margin-bottom:16px;">
            <div class="section-title">手动触发采集（自动清洗水聊 · 默认通过并沉淀）</div>
            <div class="trigger-grid">
              <div class="trigger-field">
                <label>目标群</label>
                <el-select v-model="triggerForm.chatId" clearable filterable allow-create placeholder="全部已配置群或选择指定群" style="width:220px">
                  <el-option label="全部已配置群" value="" />
                  <el-option v-for="p in policies" :key="p.chatId" :label="p.groupName" :value="p.chatId" />
                </el-select>
              </div>
              <div class="trigger-field">
                <label>目标知识库</label>
                <el-select v-model="triggerForm.targetKbId" clearable filterable placeholder="默认使用群策略目标库" style="width:200px">
                  <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
                </el-select>
              </div>
              <div class="trigger-field">
                <label>回溯（小时）</label>
                <el-input-number v-model="triggerForm.lookbackHours" :min="1" :max="720" :controls="false" style="width:92px" />
              </div>
              <div class="trigger-actions">
                <el-button type="success" :loading="triggering" @click="runManualTrigger">采集并自动沉淀</el-button>
                <el-button plain @click="openImportDialog">+ 粘贴/导入群聊记录</el-button>
              </div>
            </div>
          </section>

          <section class="panel">
            <div class="section-title">采集记录列表（关键信息默认已通过并归档）</div>
            <div class="filter-bar">
              <el-select v-model="candFilter.status" placeholder="全部状态" style="width:165px" @change="loadCandidates">
                <el-option label="全部状态" value="" />
                <el-option label="已通过（自动沉淀）" value="AUTO_CAPTURED" />
                <el-option label="已清洗水聊" value="NOISE_FILTERED" />
                <el-option label="已单独成文" value="APPROVED" />
                <el-option label="已剔除" value="IGNORED" />
              </el-select>
              <el-select v-model="candFilter.chatId" clearable placeholder="按群筛选" style="width:200px" @change="loadCandidates">
                <el-option label="全部群聊" value="" />
                <el-option v-for="p in policies" :key="p.chatId" :label="p.groupName" :value="p.chatId" />
              </el-select>
              <el-button plain @click="loadCandidates">刷新</el-button>
            </div>

            <el-table v-loading="loadingCandidates" :data="candidates" empty-text="暂无采集到的群聊消息">
              <el-table-column label="沉淀形式" width="105">
                <template #default="{ row }">
                  <el-tag size="small" type="info" effect="plain">{{ msgModeLabel(row.msgType) }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="groupName" label="群名称 / ID" width="160" show-overflow-tooltip />
              <el-table-column prop="kbName" label="目标知识库" width="140" show-overflow-tooltip />
              <el-table-column prop="senderName" label="发言人" width="105" show-overflow-tooltip />
              <el-table-column prop="content" label="内容" min-width="280" show-overflow-tooltip />
              <el-table-column label="状态" width="110">
                <template #default="{ row }">
                  <el-tag size="small" :type="candStatusType(row.reviewStatus)" effect="light">
                    {{ candStatusLabel(row.reviewStatus) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="msgTime" label="采集时间" width="165" />
              <el-table-column label="操作" width="135" fixed="right">
                <template #default="{ row }">
                  <el-button v-if="row.reviewStatus !== 'APPROVED' && row.reviewStatus !== 'NOISE_FILTERED'" link type="success" @click="approveOne(row)">单独成文</el-button>
                  <el-button v-if="row.reviewStatus !== 'IGNORED' && row.reviewStatus !== 'NOISE_FILTERED'" link type="info" @click="ignoreOne(row)">剔除</el-button>
                </template>
              </el-table-column>
            </el-table>
          </section>
        </el-tab-pane>

        <!-- Tab 4: 群聊图片与文件自动分拣沉淀 -->
        <el-tab-pane label="群聊图片与文件" name="attachments">
          <section class="panel">
            <div class="section-head">
              <div>
                <div class="section-title" style="margin-bottom:4px;">群聊图片与文件</div>
              </div>
              <div style="display:flex;gap:8px;align-items:center;">
                <input ref="attachFileInput" type="file" style="display:none" @change="onUploadAttachment" />
                <el-button type="primary" plain :loading="uploadingAttach" @click="triggerAttachUpload">+ 上传附件测试入库</el-button>
              </div>
            </div>

            <div class="filter-bar">
              <el-select v-model="attachFilter.chatId" clearable placeholder="按群筛选（硬隔离）" style="width:210px" @change="loadAttachments">
                <el-option label="全部群聊" value="" />
                <el-option v-for="p in policies" :key="p.chatId" :label="p.groupName" :value="p.chatId" />
              </el-select>
              <el-select v-model="attachFilter.mediaType" clearable placeholder="全部类型" style="width:120px" @change="loadAttachments">
                <el-option label="图片" value="image" />
                <el-option label="文件" value="file" />
              </el-select>
              <el-select v-model="attachFilter.status" clearable placeholder="全部状态" style="width:150px" @change="loadAttachments">
                <el-option label="已入库" value="SAVED" />
                <el-option label="重复已跳过" value="DUPLICATE" />
                <el-option label="表情包已过滤" value="SKIPPED_SMALL" />
              </el-select>
              <el-button plain @click="loadAttachments">刷新</el-button>
            </div>

            <el-table v-loading="loadingAttachments" :data="attachments" empty-text="暂无群聊图片或文件沉淀记录">
              <el-table-column label="类型" width="76">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.mediaType === 'image' ? 'success' : 'info'">{{ row.mediaType === 'image' ? '图片' : '文件' }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="fileName" label="文件名" min-width="200" show-overflow-tooltip />
              <el-table-column prop="groupName" label="所属群" width="145" show-overflow-tooltip />
              <el-table-column label="目标知识库 / 子目录" min-width="190" show-overflow-tooltip>
                <template #default="{ row }">{{ row.kbName }} / {{ row.folderName || '—' }}</template>
              </el-table-column>
              <el-table-column label="尺寸 / 大小" width="120">
                <template #default="{ row }">
                  <span v-if="row.imgWidth && row.imgHeight">{{ row.imgWidth }}×{{ row.imgHeight }}</span>
                  <span v-else>{{ Math.max(1, Math.round((row.fileSize || 0) / 1024)) }} KB</span>
                </template>
              </el-table-column>
              <el-table-column label="状态" width="115">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.status === 'SAVED' ? 'success' : row.status === 'DUPLICATE' ? 'warning' : 'info'">
                    {{ row.status === 'SAVED' ? '已入库' : row.status === 'DUPLICATE' ? '重复跳过' : '过滤表情包' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="remark" label="说明" min-width="175" show-overflow-tooltip />
              <el-table-column prop="createdAt" label="沉淀时间" width="155" />
              <el-table-column label="操作" width="90" fixed="right">
                <template #default="{ row }">
                  <el-button v-if="row.documentId && row.status === 'SAVED'" link type="primary" @click="router.push(`/editor/${row.documentId}`)">查看文档</el-button>
                </template>
              </el-table-column>
            </el-table>
          </section>
        </el-tab-pane>

        <!-- Tab 3: 群沉淀策略配置 -->
        <el-tab-pane label="群沉淀策略配置" name="policies">
          <section class="panel">
            <div class="section-head">
              <div>
                <div class="section-title" style="margin-bottom:4px;">企微群自动沉淀策略</div>
              </div>
              <el-button v-if="admin" type="primary" @click="openPolicyDialog(null)">+ 新增群策略</el-button>
            </div>

            <el-table v-loading="loadingPolicies" :data="policies" empty-text="暂未配置群沉淀策略">
              <el-table-column prop="groupName" label="群名称" min-width="150" />
              <el-table-column prop="chatId" label="企微群 ID" min-width="170" show-overflow-tooltip />
              <el-table-column prop="kbName" label="目标知识库" width="150" show-overflow-tooltip />
              <el-table-column label="密级 / AI 路由" width="150">
                <template #default="{ row }">
                  <el-tag size="small" :type="isSensitiveLevel(row.sensitivityLevel) ? 'warning' : 'info'" effect="light">
                    {{ sensitivityLabel(row.sensitivityLevel) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="沉淀模式" width="190">
                <template #default>
                  清洗水聊 + 免审核自动归档
                </template>
              </el-table-column>
              <el-table-column label="归档周期" width="130">
                <template #default="{ row }">
                  <span>{{ [row.archiveDaily ? '日' : '', row.archiveWeekly ? '周' : '', row.archiveMonthly ? '月' : ''].filter(Boolean).join(' / ') || '未开启' }}</span>
                </template>
              </el-table-column>
              <el-table-column label="已采消息" width="85">
                <template #default="{ row }">{{ row.messageCount ?? 0 }}</template>
              </el-table-column>
              <el-table-column label="启用" width="75">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.enabled ? 'success' : 'info'">{{ row.enabled ? '开启' : '停用' }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="190" fixed="right">
                <template #default="{ row }">
                  <el-button link type="success" @click="refreshSingleGroup(row)">刷新归档</el-button>
                  <el-button v-if="admin" link type="primary" @click="openPolicyDialog(row)">编辑</el-button>
                  <el-button v-if="admin" link type="danger" @click="removePolicy(row)">删除</el-button>
                </template>
              </el-table-column>
            </el-table>
          </section>
        </el-tab-pane>
      </el-tabs>
    </div>

    <!-- 查看归档抽屉 -->
    <el-drawer v-model="drawerVisible" :title="archiveDetail?.title || '群聊归档详情'" size="560px">
      <div v-if="archiveDetail" class="archive-detail">
        <div class="archive-detail-meta">
          <el-tag size="small" :type="periodTagType(archiveDetail.periodType)">{{ periodLabelCn(archiveDetail.periodType) }}</el-tag>
          <span>群聊：<b>{{ archiveDetail.groupName }}</b></span>
          <span>知识库：<b>{{ archiveDetail.kbName }}</b></span>
          <span>覆盖：<b>{{ archiveDetail.messageCount }} 条</b></span>
        </div>
        <div class="archive-detail-actions">
          <el-button v-if="archiveDetail.targetKbId" size="small" type="primary" plain @click="router.push(`/knowledge/${archiveDetail.targetKbId}`)">
            前往所属知识库查看文档
          </el-button>
          <el-button size="small" plain @click="copyArchiveText">复制全文</el-button>
        </div>
        <div class="archive-markdown" v-html="renderedArchiveHtml" />
      </div>
    </el-drawer>

    <!-- 导入/粘贴群聊记录弹窗 -->
    <el-dialog v-model="importDialog" title="粘贴 / 导入企微群聊记录" width="560px">
      <el-form label-position="top">
        <div class="two-col">
          <el-form-item label="选择已有群（或留空新建）">
            <el-select v-model="importForm.chatId" clearable filterable allow-create placeholder="选择群或输入群ID" style="width:100%" @change="onImportGroupChange">
              <el-option v-for="p in policies" :key="p.chatId" :label="p.groupName" :value="p.chatId" />
            </el-select>
          </el-form-item>
          <el-form-item label="群名称">
            <el-input v-model="importForm.groupName" placeholder="例如 AI技术开发 / 项目沟通群" />
          </el-form-item>
        </div>
        <el-form-item label="目标知识库">
          <el-select v-model="importForm.targetKbId" clearable filterable placeholder="留空自动按群名称新建专属知识库" style="width:100%">
            <el-option label="自动按群名称新建专属知识库（推荐）" value="" />
            <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="群聊记录（每行一条，支持「姓名：内容」或直接粘贴）">
          <el-input
            v-model="importForm.rawText"
            type="textarea"
            :rows="7"
            placeholder="例如：&#10;叶振邦 10:15：本周五前完成企微智能机器人长连接上线。&#10;王工 10:18：收到，本地 qwen2.5:3b 已开启 15 分钟驻留，响应压到 2 秒以内。&#10;李经理 10:22：客户内网部署必须关闭外网回退，只走内网本地模型。"
          />
        </el-form-item>
        <el-checkbox v-model="importForm.autoRefresh">导入后立即刷新该群「日报 / 周报 / 月报」唯一归档并入库建索</el-checkbox>
      </el-form>
      <template #footer>
        <el-button @click="importDialog = false">取消</el-button>
        <el-button type="primary" :loading="importing" @click="submitImport">确认导入并沉淀</el-button>
      </template>
    </el-dialog>

    <!-- 新建/编辑群策略弹窗 -->
    <el-dialog v-model="policyDialog" :title="policyEditing ? '编辑群沉淀策略' : '新增群沉淀策略'" width="520px">
      <el-form label-position="top">
        <div class="two-col">
          <el-form-item label="群名称" required>
            <el-input v-model="policyForm.groupName" placeholder="例如 AI技术开发" />
          </el-form-item>
          <el-form-item label="企微群 ID（留空自动生成）">
            <el-input v-model="policyForm.chatId" :disabled="policyEditing" placeholder="例如 wrHkAOHwAAh630..." />
          </el-form-item>
        </div>
        <div class="two-col">
          <el-form-item label="目标知识库">
            <el-select v-model="policyForm.targetKbId" clearable filterable placeholder="留空自动按群名称新建专属知识库" style="width:100%">
              <el-option label="自动按群名称新建专属知识库（推荐）" value="" />
              <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
            </el-select>
          </el-form-item>
          <el-form-item label="密级策略">
            <el-select v-model="policyForm.sensitivityLevel" style="width:100%">
              <el-option label="公开资料" value="PUBLIC" />
              <el-option label="内部一般" value="INTERNAL" />
              <el-option label="内部敏感（强制本地 AI）" value="SENSITIVE" />
              <el-option label="核心机密（强制本地 AI）" value="RESTRICTED" />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item label="自动化处理方式">
          <div style="font-size:12.5px;color:#0b5e96;background:#e9f5fc;padding:8px 12px;border-radius:8px;">
            自动过滤水聊与寒暄 → AI 提炼关键结论与待办 → 免审核直发并增量更新日/周/月唯一文档
          </div>
        </el-form-item>
        <el-form-item label="分层幂等归档周期">
          <div style="display:flex;gap:18px;">
            <el-checkbox v-model="policyForm.archiveDaily">群聊日报</el-checkbox>
            <el-checkbox v-model="policyForm.archiveWeekly">群聊周报</el-checkbox>
            <el-checkbox v-model="policyForm.archiveMonthly">群聊月报</el-checkbox>
          </div>
        </el-form-item>
        <el-form-item label="启用状态">
          <el-switch v-model="policyForm.enabled" active-text="开启" inactive-text="停用" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="policyDialog = false">取消</el-button>
        <el-button type="primary" :loading="savingPolicy" @click="submitPolicy">保存策略</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { chatCaptureApi } from '../../api/wecom'
import { kbApi } from '../../api/knowledge'
import { isAdmin } from '../../utils/jwt'

const router = useRouter()
const admin = ref(isAdmin())
const activeTab = ref('archives')

const kbs = ref([])
const policies = ref([])
const archives = ref([])
const candidates = ref([])

const loadingArchives = ref(false)
const loadingCandidates = ref(false)
const loadingPolicies = ref(false)
const loadingAttachments = ref(false)
const uploadingAttach = ref(false)
const attachFileInput = ref(null)
const attachments = ref([])
const attachFilter = ref({ chatId: '', mediaType: '', status: '' })
const refreshing = ref(false)

const archiveFilter = ref({ chatId: '', periodType: '' })
const candFilter = ref({ chatId: '', status: '' })
const triggering = ref(false)
const triggerForm = ref({ chatId: '', targetKbId: '', lookbackHours: 24 })

const drawerVisible = ref(false)
const archiveDetail = ref(null)

const importDialog = ref(false)
const importing = ref(false)
const importForm = ref({ chatId: '', groupName: '', targetKbId: '', rawText: '', autoRefresh: true })

const policyDialog = ref(false)
const policyEditing = ref(false)
const savingPolicy = ref(false)
const policyForm = ref({
  chatId: '', groupName: '', targetKbId: '', sensitivityLevel: 'INTERNAL',
  captureMode: 'AUTO_SUMMARY', archiveDaily: true, archiveWeekly: true, archiveMonthly: true, enabled: true
})

const periodLabelCn = type => {
  if (type === 'MONTHLY') return '群聊月报'
  if (type === 'WEEKLY') return '群聊周报'
  return '群聊日报'
}
const periodTagType = type => {
  if (type === 'MONTHLY') return 'primary'
  if (type === 'WEEKLY') return 'success'
  return 'success'
}
const isSensitiveLevel = lv => lv === 'SENSITIVE' || lv === 'RESTRICTED'
const sensitivityLabel = lv => {
  if (lv === 'RESTRICTED') return '核心机密 · 本地AI'
  if (lv === 'SENSITIVE') return '内部敏感 · 本地AI'
  if (lv === 'PUBLIC') return '公开资料'
  return '内部一般'
}
const msgModeLabel = t => {
  if (t === 'file' || t === 'image') return '文件转存'
  if (t === 'voice') return '语音转写'
  if (t === 'import') return '批量导入'
  return '文字逐条'
}
const candStatusLabel = st => {
  if (st === 'NOISE_FILTERED') return '已清洗水聊'
  if (st === 'AUTO_CAPTURED' || st === 'PENDING') return '已通过'
  if (st === 'APPROVED') return '已通过'
  return '已剔除'
}
const candStatusType = st => {
  if (st === 'NOISE_FILTERED') return 'info'
  if (st === 'APPROVED' || st === 'AUTO_CAPTURED' || st === 'PENDING') return 'success'
  return 'info'
}

const escapeHtml = s => String(s || '')
  .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')

const renderedArchiveHtml = computed(() => {
  const md = archiveDetail.value?.summaryMarkdown || ''
  return escapeHtml(md)
    .replace(/^### (.+)$/gm, '<h4>$1</h4>')
    .replace(/^## (.+)$/gm, '<h3>$1</h3>')
    .replace(/^# (.+)$/gm, '<h2>$1</h2>')
    .replace(/^&gt; (.+)$/gm, '<blockquote>$1</blockquote>')
    .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
    .replace(/^- (.+)$/gm, '<li>$1</li>')
    .replace(/(<li>.*<\/li>\n?)+/g, m => `<ul>${m}</ul>`)
    .replace(/\n/g, '<br/>')
})

const loadPolicies = async () => {
  loadingPolicies.value = true
  try {
    const res = await chatCaptureApi.listPolicies()
    policies.value = res.data || []
  } finally { loadingPolicies.value = false }
}

const loadArchives = async () => {
  loadingArchives.value = true
  try {
    const res = await chatCaptureApi.listArchives({
      chatId: archiveFilter.value.chatId || undefined,
      periodType: archiveFilter.value.periodType || undefined
    })
    archives.value = res.data || []
  } finally { loadingArchives.value = false }
}

const loadCandidates = async () => {
  loadingCandidates.value = true
  try {
    const res = await chatCaptureApi.listCandidates({
      chatId: candFilter.value.chatId || undefined,
      status: candFilter.value.status || undefined
    })
    candidates.value = res.data || []
  } finally { loadingCandidates.value = false }
}

const loadAttachments = async () => {
  loadingAttachments.value = true
  try {
    const res = await chatCaptureApi.listAttachments({
      chatId: attachFilter.value.chatId || undefined,
      mediaType: attachFilter.value.mediaType || undefined,
      status: attachFilter.value.status || undefined
    })
    attachments.value = res.data || []
  } finally { loadingAttachments.value = false }
}

const triggerAttachUpload = () => {
  if (!attachFilter.value.chatId && !policies.value.length) {
    ElMessage.warning('请先在「群沉淀策略配置」中添加或自动发现一个群')
    return
  }
  attachFileInput.value?.click()
}

const onUploadAttachment = async event => {
  const file = event.target.files?.[0]
  event.target.value = ''
  if (!file) return
  const chatId = attachFilter.value.chatId || policies.value[0]?.chatId
  if (!chatId) return
  const form = new FormData()
  form.append('file', file)
  form.append('chatId', chatId)
  uploadingAttach.value = true
  try {
    const res = await chatCaptureApi.uploadAttachment(form)
    const st = res.data?.status
    if (st === 'SAVED') ElMessage.success(`已自动分拣至「${res.data?.folderName}」`)
    else if (st === 'DUPLICATE') ElMessage.warning('该附件已在本群沉淀过，已自动去重跳过')
    else if (st === 'SKIPPED_SMALL') ElMessage.info('检测到小于 160px 的表情包/小图标，已自动跳过')
    await loadAttachments()
  } finally { uploadingAttach.value = false }
}

const onTabChange = tab => {
  if (tab === 'archives') loadArchives()
  else if (tab === 'candidates') loadCandidates()
  else if (tab === 'attachments') loadAttachments()
  else if (tab === 'policies') loadPolicies()
}

const refreshArchiveNow = async () => {
  refreshing.value = true
  try {
    const res = await chatCaptureApi.refreshArchives({
      chatId: archiveFilter.value.chatId || undefined,
      periodType: archiveFilter.value.periodType || undefined
    })
    ElMessage.success(res.data?.message || '已刷新分层归档')
    await Promise.all([loadArchives(), loadPolicies()])
  } finally { refreshing.value = false }
}

const refreshSingleGroup = async row => {
  refreshing.value = true
  try {
    const res = await chatCaptureApi.refreshArchives({ chatId: row.chatId })
    ElMessage.success(res.data?.message || `已刷新「${row.groupName}」日/周/月归档`)
    await Promise.all([loadArchives(), loadPolicies()])
  } finally { refreshing.value = false }
}

const runManualTrigger = async () => {
  triggering.value = true
  try {
    const res = await chatCaptureApi.triggerCapture({
      chatId: triggerForm.value.chatId || undefined,
      targetKbId: triggerForm.value.targetKbId || undefined,
      lookbackHours: triggerForm.value.lookbackHours || 24
    })
    ElMessage.success(res.data?.message || '已完成自动采集并沉淀')
    await Promise.all([loadPolicies(), loadArchives(), loadCandidates()])
  } finally { triggering.value = false }
}

const openArchiveDrawer = async row => {
  const res = await chatCaptureApi.getArchive(row.id)
  archiveDetail.value = res.data
  drawerVisible.value = true
}

const quickRenameGroup = async row => {
  try {
    const { value } = await ElMessageBox.prompt('企微长连接仅返回群 ID，请输入该群在企业微信中的真实群名称：', '设置真实群名称', {
      inputValue: row.groupName && !String(row.groupName).startsWith('wr') ? row.groupName : '',
      inputPlaceholder: '例如：AI技术开发 / 研发沟通群',
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputValidator: v => (v && v.trim().length > 0) || '请输入群名称'
    })
    const existing = policies.value.find(p => p.chatId === row.chatId)
    await chatCaptureApi.savePolicy({
      chatId: row.chatId,
      groupName: value.trim(),
      targetKbId: existing?.targetKbId || row.targetKbId || '',
      sensitivityLevel: existing?.sensitivityLevel || 'INTERNAL',
      captureMode: 'AUTO_SUMMARY',
      archiveDaily: existing ? existing.archiveDaily : true,
      archiveWeekly: existing ? existing.archiveWeekly : true,
      archiveMonthly: existing ? existing.archiveMonthly : true,
      enabled: existing ? existing.enabled : true
    })
    ElMessage.success(`群名称与专属知识库已同步更新为「${value.trim()}」`)
    await Promise.all([loadKbs(), loadPolicies(), loadArchives(), loadCandidates()])
  } catch (_) { /* cancelled */ }
}

const copyArchiveText = async () => {
  if (!archiveDetail.value?.summaryMarkdown) return
  await navigator.clipboard.writeText(archiveDetail.value.summaryMarkdown)
  ElMessage.success('已复制归档全文')
}

const openImportDialog = () => {
  const firstPolicy = policies.value[0]
  importForm.value = {
    chatId: archiveFilter.value.chatId || firstPolicy?.chatId || '',
    groupName: firstPolicy?.groupName || '企微工作群',
    targetKbId: firstPolicy?.targetKbId || '',
    rawText: '',
    autoRefresh: true
  }
  importDialog.value = true
}

const onImportGroupChange = val => {
  const matched = policies.value.find(p => p.chatId === val)
  if (matched) {
    importForm.value.groupName = matched.groupName
    importForm.value.targetKbId = matched.targetKbId
  }
}

const submitImport = async () => {
  if (!importForm.value.rawText.trim()) {
    return ElMessage.warning('请先粘贴群聊记录内容')
  }
  importing.value = true
  try {
    const res = await chatCaptureApi.importTranscript(importForm.value)
    ElMessage.success(res.data?.message || '导入并沉淀完成')
    importDialog.value = false
    await Promise.all([loadPolicies(), loadArchives(), loadCandidates()])
  } finally { importing.value = false }
}

const approveOne = async row => {
  await chatCaptureApi.approveCandidate(row.id, row.targetKbId)
  ElMessage.success('已审核通过并入库建索')
  await loadCandidates()
}

const ignoreOne = async row => {
  await chatCaptureApi.ignoreCandidate(row.id)
  ElMessage.success('已忽略该条消息')
  await loadCandidates()
}

const openPolicyDialog = row => {
  if (row) {
    policyEditing.value = true
    policyForm.value = {
      chatId: row.chatId,
      groupName: row.groupName,
      targetKbId: row.targetKbId || '',
      sensitivityLevel: row.sensitivityLevel || 'INTERNAL',
      captureMode: row.captureMode || 'AUTO_SUMMARY',
      archiveDaily: Boolean(row.archiveDaily),
      archiveWeekly: Boolean(row.archiveWeekly),
      archiveMonthly: Boolean(row.archiveMonthly),
      enabled: Boolean(row.enabled)
    }
  } else {
    policyEditing.value = false
    policyForm.value = {
      chatId: '',
      groupName: '',
      targetKbId: '',
      sensitivityLevel: 'INTERNAL',
      captureMode: 'AUTO_SUMMARY',
      archiveDaily: true,
      archiveWeekly: true,
      archiveMonthly: true,
      enabled: true
    }
  }
  policyDialog.value = true
}

const submitPolicy = async () => {
  if (!policyForm.value.groupName.trim()) {
    return ElMessage.warning('请填写群名称')
  }
  savingPolicy.value = true
  try {
    await chatCaptureApi.savePolicy(policyForm.value)
    ElMessage.success('群沉淀策略已保存（如未指定则已自动创建群专属知识库）')
    policyDialog.value = false
    await Promise.all([loadKbs(), loadPolicies()])
  } finally { savingPolicy.value = false }
}

const removePolicy = async row => {
  await ElMessageBox.confirm(`确认删除「${row.groupName}」的群沉淀策略吗？已生成的归档文档不会被删除。`, '删除确认', { type: 'warning' })
  await chatCaptureApi.deletePolicy(row.chatId)
  ElMessage.success('已删除群策略')
  await loadPolicies()
}

const loadKbs = async () => {
  const kbRes = await kbApi.list().catch(() => ({ data: [] }))
  kbs.value = kbRes.data || []
}

onMounted(async () => {
  await Promise.all([
    loadKbs(),
    loadPolicies(),
    loadArchives()
  ])
})
</script>

<style scoped>
.capture-page { max-width: 1460px; margin: 0 auto; padding: 24px 36px 48px; color: var(--smartdoc-text, #102a43); }
.info-banner {
  display: flex; align-items: flex-start; gap: 12px;
  padding: 14px 18px; margin-bottom: 18px; border-radius: 12px;
  background: #e9f5fc; border: 1px solid #b5d9ee; color: #0b5e96; font-size: 13.5px; line-height: 1.65;
}
.info-dot {
  flex: 0 0 20px; width: 20px; height: 20px; margin-top: 2px; border-radius: 50%;
  background: #0e74b8; color: #fff; font-size: 12px; font-weight: 700;
  display: inline-flex; align-items: center; justify-content: center;
}
.capture-tabs :deep(.el-tabs__item) {
  font-size: 14px;
  font-weight: 500;
  background: transparent !important;
  padding: 0 18px !important;
  color: #3a546c;
}
.capture-tabs :deep(.el-tabs__item.is-active) {
  color: #0e74b8 !important;
  font-weight: 600;
  background: transparent !important;
}
.capture-tabs :deep(.el-tabs__active-bar) {
  background-color: #0e74b8 !important;
  height: 2.5px;
}
.panel :deep(.el-table__empty-text) {
  line-height: 1.8 !important;
  padding: 28px 16px;
}
.group-name-cell { display: inline-flex; align-items: center; gap: 6px; max-width: 100%; }
.group-name-text { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.inline-rename-btn {
  flex: none; border: 0; background: transparent; color: #526a7e; padding: 2px 4px; border-radius: 5px;
  cursor: pointer; display: inline-flex; align-items: center; justify-content: center; font-size: 13px;
  transition: background .14s ease, color .14s ease;
}
.inline-rename-btn:hover { background: #e9f5fc; color: #0e74b8; }
.panel {
  padding: 20px 22px; border-radius: 14px;
  border: 1px solid #d5e8f2; background: rgba(255, 255, 255, 0.88);
}
.section-title { font-size: 16px; font-weight: 600; color: #102a43; margin-bottom: 14px; }
.section-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; margin-bottom: 14px; }
.section-sub { margin: 0; font-size: 12.5px; color: #526a7e; }
.filter-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 16px; }
.trigger-grid { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; }
.trigger-field { display: flex; align-items: center; gap: 8px; font-size: 13px; color: #3a546c; }
.trigger-field label { white-space: nowrap; font-weight: 500; }
.trigger-actions { display: flex; align-items: center; gap: 8px; }
.two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.archive-detail-meta { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; font-size: 13px; color: #3a546c; margin-bottom: 12px; }
.archive-detail-actions { display: flex; gap: 8px; margin-bottom: 16px; }
.archive-markdown {
  padding: 16px 18px; border-radius: 10px; background: #f8faf7; border: 1px solid #e1f2fa;
  font-size: 14px; line-height: 1.75; color: #102a43;
}
.archive-markdown :deep(h2) { margin: 0 0 10px; font-size: 17px; color: #102a43; }
.archive-markdown :deep(h3) { margin: 14px 0 6px; font-size: 15px; color: #0d4772; }
.archive-markdown :deep(blockquote) { margin: 0 0 12px; padding: 6px 12px; border-left: 3px solid #0e74b8; background: #e9f5fc; color: #3a546c; font-size: 12.5px; }
.archive-markdown :deep(ul) { margin: 4px 0 10px; padding-left: 20px; }
@media (max-width: 900px) { .capture-page { padding: 16px; } .two-col { grid-template-columns: 1fr; } }
</style>
