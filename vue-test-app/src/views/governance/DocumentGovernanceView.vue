<template>
  <AppShell active="governance">
    <div class="gov-page">
      <header class="page-heading">
        <div><h1><el-icon><Stamp /></el-icon>文档治理</h1></div>
        <div style="display:flex;gap:8px;flex-wrap:wrap;">
          <el-button plain :loading="backfilling" @click="runBackfill"><el-icon><FolderAdd /></el-icon>补录存量文档</el-button>
          <el-button @click="loadAll"><el-icon><Refresh /></el-icon>刷新台账</el-button>
        </div>
      </header>

      <el-tabs v-model="activeTab" class="gov-tabs" @tab-change="onTabChange">
        <!-- Tab 1: 文档台账（收拢审核发布、批量审批与按目录指派责任人） -->
        <el-tab-pane :label="`文档台账 (${rows.length})`" name="ledger">
          <section class="gov-stats">
            <button v-for="item in summaryCards" :key="item.key" type="button" class="stat-card" :class="{ active: statusFilter === item.key }" @click="statusFilter = item.key">
              <span>{{ item.label }}</span><strong>{{ item.count }}</strong>
            </button>
          </section>

          <section class="gov-panel">
            <div class="filters">
              <el-select v-model="kbFilter" clearable filterable placeholder="全部知识库" style="width: 180px" @change="loadLedger">
                <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
              </el-select>
              <el-select v-model="statusFilter" placeholder="全部状态" style="width: 130px">
                <el-option label="全部状态" value="all" /><el-option label="30天内到期" value="expiring" /><el-option v-for="item in states" :key="item.value" :label="item.label" :value="item.value" />
              </el-select>
              <el-select v-model="expiringDays" clearable placeholder="到期筛选" style="width: 125px">
                <el-option v-for="d in [7, 30, 90]" :key="d" :label="`${d} 天内到期`" :value="d" />
              </el-select>
              <el-input v-model="keyword" clearable placeholder="搜索文号、标题或责任人" style="width: 220px"><template #prefix><el-icon><Search /></el-icon></template></el-input>

              <div class="filters-right">
                <el-dropdown trigger="click" :disabled="!selectedRows.length" @command="handleBatchCommand">
                  <el-button type="primary" plain :disabled="!selectedRows.length">
                    批量操作{{ selectedRows.length ? ` (${selectedRows.length})` : '' }}<el-icon class="el-icon--right"><ArrowDown /></el-icon>
                  </el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item command="submit_review">批量提交审核</el-dropdown-item>
                      <el-dropdown-item command="approve">批量审核通过并发布</el-dropdown-item>
                      <el-dropdown-item command="reject">批量驳回至草稿</el-dropdown-item>
                      <el-dropdown-item command="deactivate">批量停用 / 失效</el-dropdown-item>
                      <el-dropdown-item command="archive">批量归档</el-dropdown-item>
                      <el-dropdown-item command="assign_owner" divided>批量指派责任人</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
                <el-button plain @click="openFolderOwnerDialog">按库/目录指派责任人</el-button>
              </div>
            </div>

            <div v-if="loading" class="table-loading"><el-icon class="is-loading"><Loading /></el-icon>正在加载治理台账…</div>
            <div v-else-if="!filteredRows.length" class="empty-ledger">
              <el-icon><Files /></el-icon><h3>没有符合条件的文档</h3><p>上传文档后会自动登记到治理台账，可在这里批量审核、发布或调整责任人。</p>
            </div>
            <el-table v-else :data="pagedRows" row-key="documentId" @selection-change="rs => selectedRows = rs">
              <el-table-column type="selection" width="42" />
              <el-table-column label="文档" min-width="290">
                <template #default="{ row }">
                  <button type="button" class="doc-link" @click="openDoc(row)"><span class="doc-badge"><el-icon><Document /></el-icon></span><span><strong>{{ row.title || '未命名文档' }}</strong><small>{{ row.docNo }} · {{ row.kbName || '未归属知识库' }} · {{ row.folderName || '根目录' }}</small></span></button>
                </template>
              </el-table-column>
              <el-table-column prop="docVersion" label="版本" width="80" />
              <el-table-column label="状态" width="102"><template #default="{ row }"><span class="state-badge" :class="row.status">{{ stateLabel(row.status) }}</span></template></el-table-column>
              <el-table-column label="检索资格" width="128">
                <template #default="{ row }"><span class="retrieval-badge" :class="{ off: !row.retrievable }"><i></i>{{ row.retrievable ? '可参与检索' : '已退出检索' }}</span></template>
              </el-table-column>
              <el-table-column label="责任人" width="115"><template #default="{ row }">{{ row.ownerName || '未指派' }}</template></el-table-column>
              <el-table-column label="生效期" width="190"><template #default="{ row }">{{ dateText(row.effectiveFrom) }}<span class="date-sep"> → </span>{{ dateText(row.effectiveTo) }}</template></el-table-column>
              <el-table-column label="操作" width="130" fixed="right">
                <template #default="{ row }">
                  <el-button link type="success" size="small" @click="openPreview(row)">预览</el-button>
                  <el-button link type="primary" size="small" @click="openReview(row)">治理</el-button>
                </template>
              </el-table-column>
            </el-table>
            <div v-if="filteredRows.length" class="pagination-row">
              <span>共 {{ filteredRows.length }} 份受控文档</span>
              <el-pagination v-model:current-page="page" v-model:page-size="pageSize" :total="filteredRows.length" :page-sizes="[10, 20, 50, 100]" layout="prev, pager, next, sizes" background small />
            </div>
          </section>
        </el-tab-pane>

        <!-- Tab 2: 文件夹级上传/删除审批队列 -->
        <el-tab-pane name="folderApprovals">
          <template #label>
            <span>文件夹审批<el-badge v-if="pendingApprovalCount > 0" :value="pendingApprovalCount" class="tab-badge" /></span>
          </template>
          <section class="gov-panel">
            <div class="filters">
              <el-select v-model="approvalFilter.status" style="width:140px" @change="loadFolderApprovals">
                <el-option label="待审批" value="pending" />
                <el-option label="已通过" value="approved" />
                <el-option label="已驳回" value="rejected" />
                <el-option label="全部记录" value="all" />
              </el-select>
              <el-select v-model="approvalFilter.kbId" clearable filterable placeholder="全部知识库" style="width:190px" @change="loadFolderApprovals">
                <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
              </el-select>
              <div class="filters-right">
                <el-input v-model="approvalReason" placeholder="审批备注/驳回原因（可选）" style="width:220px" />
                <el-button type="primary" :disabled="!selectedApprovals.length" :loading="decidingApprovals" @click="decideApprovals('approve')">
                  批量通过{{ selectedApprovals.length ? ` (${selectedApprovals.length})` : '' }}
                </el-button>
                <el-button type="danger" plain :disabled="!selectedApprovals.length" :loading="decidingApprovals" @click="decideApprovals('reject')">
                  批量驳回
                </el-button>
              </div>
            </div>

            <el-table v-loading="loadingApprovals" :data="folderApprovals" row-key="id" empty-text="当前没有待处理的文件夹上传或删除审批" @selection-change="rs => selectedApprovals = rs">
              <el-table-column type="selection" width="42" :selectable="r => r.status === 'pending'" />
              <el-table-column label="申请类型" width="100">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.actionType === 'delete' ? 'danger' : 'warning'">
                    {{ row.actionType === 'delete' ? '删除审批' : '上传审批' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="documentTitle" label="文档标题" min-width="220" show-overflow-tooltip />
              <el-table-column label="所属知识库 / 目录" min-width="200">
                <template #default="{ row }">{{ row.kbName || row.knowledgeBaseId }} / {{ row.folderName || '目录' }}</template>
              </el-table-column>
              <el-table-column prop="requesterName" label="申请人" width="110" />
              <el-table-column label="状态" width="95">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.status === 'approved' ? 'success' : row.status === 'rejected' ? 'danger' : 'warning'">
                    {{ row.status === 'approved' ? '已通过' : row.status === 'rejected' ? '已驳回' : '待审批' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="reason" label="审批备注" min-width="150" show-overflow-tooltip />
              <el-table-column label="申请时间" width="160">
                <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
              </el-table-column>
            </el-table>
          </section>
        </el-tab-pane>

        <!-- Tab 3: 页面级可见权限矩阵 & 全局模块开关（仅系统管理员） -->
        <el-tab-pane v-if="isAdminUser" label="页面权限与模块开关" name="pageAcl">
          <section class="gov-panel">
            <div class="filters" style="justify-content:flex-end;">
              <el-button type="primary" :loading="savingAcl" @click="savePageAcl">保存页面权限</el-button>
            </div>
            <el-table v-loading="loadingAcl" :data="aclPolicy.pages" row-key="key">
              <el-table-column label="功能页面" min-width="170">
                <template #default="{ row }">
                  <strong>{{ row.label }}</strong>
                  <el-tag v-if="row.core" size="small" type="info" style="margin-left:6px">核心</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="desc" label="功能说明" min-width="260" show-overflow-tooltip />
              <el-table-column v-for="role in aclPolicy.roles" :key="role.key" :label="role.label" width="128" align="center">
                <template #default="{ row }">
                  <el-checkbox
                    :model-value="hasRolePage(role.key, row.key)"
                    :disabled="row.key === 'workbench' || isGlobalDisabled(row.key)"
                    @change="val => toggleRolePage(role.key, row.key, val)"
                  />
                </template>
              </el-table-column>
              <el-table-column label="全局启用" width="110" align="center">
                <template #default="{ row }">
                  <el-switch
                    :model-value="!isGlobalDisabled(row.key)"
                    :disabled="row.core"
                    @change="val => toggleGlobalEnabled(row.key, val)"
                  />
                </template>
              </el-table-column>
            </el-table>
          </section>
        </el-tab-pane>

        <!-- Tab 4: 企业同义词与术语词典（热更新查询扩展） -->
        <el-tab-pane label="术语词典" name="glossary">
          <section class="gov-panel">
            <div class="filters">
              <el-input v-model="glossaryKeyword" clearable placeholder="搜索标准术语、同义词或分类" style="width:260px">
                <template #prefix><el-icon><Search /></el-icon></template>
              </el-input>
              <el-tag size="small" type="info">自定义 {{ glossaryMeta.customCount }}</el-tag>
              <el-tag size="small" type="info" effect="plain">系统内置 {{ glossaryMeta.builtinCount }}</el-tag>
              <div class="filters-right">
                <el-button plain @click="loadGlossary">刷新</el-button>
                <el-button v-if="isAdminUser" type="primary" @click="openGlossaryDialog(null)">+ 新增词条</el-button>
              </div>
            </div>
            <el-table v-loading="loadingGlossary" :data="filteredGlossary" row-key="id" size="small" empty-text="暂无匹配词条">
              <el-table-column prop="canonical" label="标准术语" min-width="180" />
              <el-table-column label="同义词 / 简称" min-width="320">
                <template #default="{ row }">
                  <el-tag v-for="a in (row.aliases || [])" :key="a" size="small" effect="plain" style="margin:2px 6px 2px 0">{{ a }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="来源 / 分类" width="130">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.builtin ? 'info' : 'primary'">{{ row.builtin ? '系统内置' : (row.category || '自定义') }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="130" fixed="right">
                <template #default="{ row }">
                  <template v-if="!row.builtin && isAdminUser">
                    <el-button link type="primary" size="small" @click="openGlossaryDialog(row)">编辑</el-button>
                    <el-button link type="danger" size="small" @click="removeGlossary(row)">删除</el-button>
                  </template>
                  <span v-else style="color:#8299ab;font-size:12px;">只读</span>
                </template>
              </el-table-column>
            </el-table>
          </section>
        </el-tab-pane>
      </el-tabs>
    </div>

    <el-drawer v-model="drawerVisible" size="620px" class="gov-drawer" destroy-on-close>
      <template #header><div class="drawer-title"><span>文档治理</span><span v-if="current" class="state-badge" :class="current.status">{{ stateLabel(current.status) }}</span></div></template>
      <template v-if="current">
        <div class="drawer-doc-head">
          <div class="doc-badge large"><el-icon><Document /></el-icon></div>
          <div><strong>{{ current.title }}</strong><span>{{ current.docNo }} · {{ current.kbName || '未归属知识库' }} · 当前 {{ current.docVersion }}</span></div>
          <el-button link type="success" @click="openPreview(current)">预览正文</el-button>
          <el-button link type="primary" @click="openDoc(current)">打开文档</el-button>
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
      </template>
    </el-drawer>

    <!-- 右侧文档正文快速预览抽屉（无需跳页即可边审边看） -->
    <el-drawer v-model="previewVisible" size="680px" destroy-on-close>
      <template #header>
        <div class="drawer-title">
          <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:410px">{{ previewDoc?.title || '文档预览' }}</span>
          <span v-if="previewDoc" class="state-badge" :class="previewDoc.status">{{ stateLabel(previewDoc.status) }}</span>
        </div>
      </template>
      <div v-loading="previewLoading" class="preview-drawer-body">
        <template v-if="previewDoc">
          <el-descriptions :column="2" border size="small" style="margin-bottom:14px">
            <el-descriptions-item label="知识库">{{ previewDoc.kbName || '默认知识库' }}</el-descriptions-item>
            <el-descriptions-item label="所属目录">{{ previewDoc.folderName || '根目录' }}</el-descriptions-item>
            <el-descriptions-item label="文号 / 版本">{{ previewDoc.docNo || '—' }} · {{ previewDoc.docVersion || '—' }}</el-descriptions-item>
            <el-descriptions-item label="责任人">{{ previewDoc.ownerName || '未指派' }}</el-descriptions-item>
          </el-descriptions>
          <div style="display:flex;gap:8px;margin-bottom:12px;">
            <el-button size="small" type="primary" plain @click="previewVisible = false; openReview(previewDoc)">进入治理审批</el-button>
            <el-button size="small" plain @click="openDoc(previewDoc)">在编辑器中打开</el-button>
          </div>
          <div v-if="previewContent" class="preview-content-box">{{ previewContent }}</div>
          <el-empty v-else description="该文档暂无可预览的提取正文" :image-size="64" />
        </template>
      </div>
    </el-drawer>

    <el-dialog v-model="batchOwnerVisible" title="批量指派文档责任人" width="440px">
      <p class="dialog-hint">将为选中的 {{ selectedRows.length }} 份文档设置责任人。</p>
      <el-select v-model="batchOwnerId" clearable filterable placeholder="选择责任人" style="width:100%"><el-option v-for="u in users" :key="u.id" :label="`${u.nickname || u.username} (${u.username})`" :value="String(u.id)" /></el-select>
      <template #footer><el-button @click="batchOwnerVisible = false">取消</el-button><el-button type="primary" :loading="batchSaving" @click="saveBatchOwner">确认指派</el-button></template>
    </el-dialog>

    <el-dialog v-model="folderOwnerVisible" title="按知识库 / 目录批量指派责任人" width="460px">
      <el-form label-position="top">
        <el-form-item label="目标知识库" required>
          <el-select v-model="folderOwnerForm.knowledgeBaseId" filterable placeholder="选择知识库" style="width:100%" @change="loadTargetFolders">
            <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="目标目录（留空表示整库全部文档）">
          <el-select v-model="folderOwnerForm.folderId" clearable placeholder="整库全部文档" style="width:100%">
            <el-option label="根目录（未分组）" value="__ROOT__" />
            <el-option v-for="f in targetFolders" :key="f.id" :label="f.name" :value="f.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="指派责任人">
          <el-select v-model="folderOwnerForm.ownerUserId" clearable filterable placeholder="选择责任人" style="width:100%">
            <el-option v-for="u in users" :key="u.id" :label="`${u.nickname || u.username} (${u.username})`" :value="String(u.id)" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="folderOwnerVisible = false">取消</el-button>
        <el-button type="primary" :loading="batchSaving" @click="saveFolderOwner">立即批量指派</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="glossaryVisible" :title="glossaryForm.id ? '编辑术语词条' : '新增术语词条'" width="460px">
      <el-form label-position="top">
        <el-form-item label="标准术语" required>
          <el-input v-model="glossaryForm.canonical" maxlength="128" placeholder="例如：CRM客户管理系统" />
        </el-form-item>
        <el-form-item label="同义词 / 简称（逗号分隔）" required>
          <el-input v-model="glossaryForm.aliasesText" type="textarea" :rows="3" placeholder="例如：小客, 客户系统, CRM" />
        </el-form-item>
        <el-form-item label="分类（可选）">
          <el-input v-model="glossaryForm.category" maxlength="64" placeholder="例如：内部系统 / 财务制度 / 产线术语" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="glossaryVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingGlossary" @click="saveGlossary">保存</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { glossaryApi, governanceApi, kbApi, kbFolderApi, pageAclApi } from '../../api/knowledge'
import { docApi } from '../../api/document'
import { isAdmin } from '../../utils/jwt'

const route = useRoute()
const router = useRouter()
const isAdminUser = ref(isAdmin())
const activeTab = ref('ledger')

const rows = ref([])
const kbs = ref([])
const users = ref([])
const loading = ref(false)
const backfilling = ref(false)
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
const previewVisible = ref(false)
const previewLoading = ref(false)
const previewDoc = ref(null)
const previewContent = ref('')

const folderOwnerVisible = ref(false)
const folderOwnerForm = ref({ knowledgeBaseId: '', folderId: '', ownerUserId: '' })
const targetFolders = ref([])

const folderApprovals = ref([])
const loadingApprovals = ref(false)
const decidingApprovals = ref(false)
const selectedApprovals = ref([])
const approvalFilter = ref({ status: 'pending', kbId: '' })
const approvalReason = ref('')
const pendingApprovalCount = computed(() => folderApprovals.value.filter(r => r.status === 'pending').length)

const loadingAcl = ref(false)
const savingAcl = ref(false)
const aclPolicy = ref({ pages: [], roles: [], globalDisabled: [], rolePages: {} })

const loadingGlossary = ref(false)
const savingGlossary = ref(false)
const glossaryVisible = ref(false)
const glossaryKeyword = ref('')
const glossaryItems = ref([])
const glossaryMeta = ref({ customCount: 0, builtinCount: 0 })
const glossaryForm = ref({ id: '', canonical: '', aliasesText: '', category: '' })
const filteredGlossary = computed(() => {
  const kw = glossaryKeyword.value.trim().toLowerCase()
  if (!kw) return glossaryItems.value
  return glossaryItems.value.filter(item =>
    `${item.canonical || ''} ${(item.aliases || []).join(' ')} ${item.category || ''}`.toLowerCase().includes(kw))
})

const states = [
  { value: 'draft', label: '草稿' }, { value: 'in_review', label: '待审核' }, { value: 'published', label: '已发布' },
  { value: 'expired', label: '已过期' }, { value: 'superseded', label: '已被替代' }, { value: 'archived', label: '已归档' }
]
const stateLabels = Object.fromEntries(states.map(s => [s.value, s.label]))
const stateLabel = value => stateLabels[value] || value
const dateText = value => value ? String(value).slice(0, 10) : '长期'
const formatDateTime = v => v ? String(v).replace('T', ' ').slice(0, 16) : '—'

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
    if (text && !`${row.title || ''} ${row.docNo || ''} ${row.ownerName || ''} ${row.kbName || ''} ${row.folderName || ''}`.toLowerCase().includes(text)) return false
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
    const [ledgerRes, kbRes, userRes] = await Promise.all([
      governanceApi.ledger(kbFilter.value ? { kbId: kbFilter.value } : {}),
      kbApi.list(),
      governanceApi.users()
    ])
    rows.value = ledgerRes.data || []
    kbs.value = kbRes.data || []
    users.value = userRes.data || []
  } finally { loading.value = false }
  loadFolderApprovals()
}
const loadLedger = async () => { const res = await governanceApi.ledger(kbFilter.value ? { kbId: kbFilter.value } : {}); rows.value = res.data || []; page.value = 1 }
const loadFolderApprovals = async () => {
  loadingApprovals.value = true
  try {
    const res = await governanceApi.folderApprovals({
      status: approvalFilter.value.status,
      kbId: approvalFilter.value.kbId || undefined
    })
    folderApprovals.value = res.data || []
  } catch (_) { folderApprovals.value = [] } finally { loadingApprovals.value = false }
}
const loadPageAcl = async () => {
  if (!isAdminUser.value) return
  loadingAcl.value = true
  try {
    const res = await pageAclApi.getPolicy()
    aclPolicy.value = res.data || { pages: [], roles: [], globalDisabled: [], rolePages: {} }
  } finally { loadingAcl.value = false }
}
const loadGlossary = async () => {
  loadingGlossary.value = true
  try {
    const res = await glossaryApi.list()
    const d = res.data || {}
    glossaryItems.value = d.items || []
    glossaryMeta.value = { customCount: d.customCount || 0, builtinCount: d.builtinCount || 0 }
  } catch (_) { glossaryItems.value = [] } finally { loadingGlossary.value = false }
}
const openGlossaryDialog = row => {
  glossaryForm.value = row
    ? { id: row.id, canonical: row.canonical || '', aliasesText: (row.aliases || []).join(', '), category: row.category || '' }
    : { id: '', canonical: '', aliasesText: '', category: '' }
  glossaryVisible.value = true
}
const saveGlossary = async () => {
  if (!glossaryForm.value.canonical.trim() || !glossaryForm.value.aliasesText.trim()) {
    ElMessage.warning('请填写标准术语与同义词')
    return
  }
  savingGlossary.value = true
  try {
    await glossaryApi.save({
      id: glossaryForm.value.id || undefined,
      canonical: glossaryForm.value.canonical.trim(),
      aliases: glossaryForm.value.aliasesText,
      category: glossaryForm.value.category.trim()
    })
    ElMessage.success('术语词条已保存并立即生效')
    glossaryVisible.value = false
    await loadGlossary()
  } finally { savingGlossary.value = false }
}
const removeGlossary = async row => {
  try {
    await ElMessageBox.confirm(`确认删除自定义术语「${row.canonical}」？`, '删除确认', { type: 'warning' })
    await glossaryApi.remove(row.id)
    ElMessage.success('已删除词条')
    await loadGlossary()
  } catch (_) { /* cancelled */ }
}
const onTabChange = tab => {
  if (tab === 'folderApprovals') loadFolderApprovals()
  if (tab === 'pageAcl') loadPageAcl()
  if (tab === 'glossary') loadGlossary()
}

onMounted(loadAll)
watch([statusFilter, expiringDays, keyword, pageSize], () => { page.value = 1 })

const runBackfill = async () => {
  backfilling.value = true
  try {
    const res = await governanceApi.backfill()
    ElMessage.success(`已完成存量文档检查，补录 ${res.data?.backfilled ?? 0} 份文档`)
    await loadLedger()
  } finally { backfilling.value = false }
}

const openDoc = row => router.push(`/editor/${row.documentId}`)
const openPreview = async row => {
  previewDoc.value = row
  previewContent.value = ''
  previewVisible.value = true
  previewLoading.value = true
  try {
    const res = await docApi.getDocDetail(row.documentId)
    previewContent.value = res?.data?.content || ''
  } catch (_) {
    previewContent.value = ''
  } finally { previewLoading.value = false }
}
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

const handleBatchCommand = async command => {
  if (command === 'assign_owner') {
    batchOwnerVisible.value = true
    return
  }
  let reason = ''
  if (command === 'reject' || command === 'deactivate') {
    try {
      const prompt = await ElMessageBox.prompt('请填写批量操作原因：', command === 'reject' ? '批量驳回' : '批量停用/失效', {
        inputPlaceholder: '必填',
        confirmButtonText: '确认执行',
        cancelButtonText: '取消'
      })
      reason = String(prompt.value || '').trim()
      if (!reason) { ElMessage.warning('必须填写原因'); return }
    } catch (_) { return }
  }
  const ids = selectedRows.value.map(r => r.documentId)
  const res = await governanceApi.batchTransition({ documentIds: ids, action: command, reason })
  const ok = res.data?.succeededCount ?? 0
  const fail = res.data?.failedCount ?? 0
  if (ok > 0 && fail === 0) ElMessage.success(`批量操作完成：成功 ${ok} 份`)
  else if (ok > 0) ElMessage.warning(`批量操作部分完成：成功 ${ok} 份，跳过/失败 ${fail} 份`)
  else ElMessage.error(`未能执行：${res.data?.failed?.[0]?.error || '请检查所选文档状态'}`)
  await loadLedger()
}

const saveBatchOwner = async () => {
  batchSaving.value = true
  try {
    const res = await governanceApi.batchOwner({
      documentIds: selectedRows.value.map(r => r.documentId),
      ownerUserId: batchOwnerId.value || null
    })
    ElMessage.success(`已为 ${res.data?.updatedCount ?? selectedRows.value.length} 份文档更新责任人`)
    batchOwnerVisible.value = false
    await loadLedger()
  } finally { batchSaving.value = false }
}

const openFolderOwnerDialog = async () => {
  folderOwnerForm.value = { knowledgeBaseId: kbFilter.value || (kbs.value[0]?.id || ''), folderId: '', ownerUserId: '' }
  folderOwnerVisible.value = true
  await loadTargetFolders()
}
const loadTargetFolders = async () => {
  if (!folderOwnerForm.value.knowledgeBaseId) { targetFolders.value = []; return }
  const res = await kbFolderApi.list(folderOwnerForm.value.knowledgeBaseId).catch(() => ({ data: [] }))
  targetFolders.value = res.data || []
}
const saveFolderOwner = async () => {
  if (!folderOwnerForm.value.knowledgeBaseId) { ElMessage.warning('请选择目标知识库'); return }
  batchSaving.value = true
  try {
    const res = await governanceApi.batchOwner({
      knowledgeBaseId: folderOwnerForm.value.knowledgeBaseId,
      folderId: folderOwnerForm.value.folderId || '',
      ownerUserId: folderOwnerForm.value.ownerUserId || null
    })
    ElMessage.success(`已按目录批量更新 ${res.data?.updatedCount ?? 0} 份文档责任人`)
    folderOwnerVisible.value = false
    await loadLedger()
  } finally { batchSaving.value = false }
}

const decideApprovals = async decision => {
  decidingApprovals.value = true
  try {
    const res = await governanceApi.batchDecideFolderApprovals({
      ids: selectedApprovals.value.map(r => r.id),
      decision,
      reason: approvalReason.value
    })
    const ok = res.data?.succeededCount ?? 0
    const fail = res.data?.failedCount ?? 0
    ElMessage.success(`审批完成：成功 ${ok} 条${fail ? `，失败 ${fail} 条` : ''}`)
    approvalReason.value = ''
    await Promise.all([loadFolderApprovals(), loadLedger()])
  } finally { decidingApprovals.value = false }
}

const isGlobalDisabled = key => (aclPolicy.value.globalDisabled || []).includes(key)
const hasRolePage = (roleKey, pageKey) => ((aclPolicy.value.rolePages || {})[roleKey] || []).includes(pageKey)
const toggleRolePage = (roleKey, pageKey, enabled) => {
  const rp = { ...(aclPolicy.value.rolePages || {}) }
  const list = [...(rp[roleKey] || [])]
  if (enabled && !list.includes(pageKey)) list.push(pageKey)
  if (!enabled) {
    const idx = list.indexOf(pageKey)
    if (idx >= 0) list.splice(idx, 1)
  }
  rp[roleKey] = list
  aclPolicy.value = { ...aclPolicy.value, rolePages: rp }
}
const toggleGlobalEnabled = (pageKey, enabled) => {
  const disabled = new Set(aclPolicy.value.globalDisabled || [])
  if (enabled) disabled.delete(pageKey)
  else disabled.add(pageKey)
  aclPolicy.value = { ...aclPolicy.value, globalDisabled: [...disabled] }
}
const savePageAcl = async () => {
  savingAcl.value = true
  try {
    const res = await pageAclApi.savePolicy({
      globalDisabled: aclPolicy.value.globalDisabled,
      rolePages: aclPolicy.value.rolePages
    })
    aclPolicy.value = res.data || aclPolicy.value
    window.dispatchEvent(new CustomEvent('smartdoc-page-acl-updated'))
    ElMessage.success('页面权限与模块开关已保存并实时生效')
  } finally { savingAcl.value = false }
}
</script>

<style scoped>
.gov-page { max-width: 1540px; margin: 0 auto; padding: 32px 40px 48px; color: var(--smartdoc-text, #102a43); }
.page-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 18px; margin-bottom: 18px; }.page-heading h1 { display: flex; align-items: center; gap: 11px; margin: 0; font-size: 28px; color: #102a43; }.page-heading h1 .el-icon { color: #3a546c; font-size: 29px; }.page-heading p { margin: 8px 0 0; color: #526a7e; font-size: 13px; }
.gov-tabs :deep(.el-tabs__item) { font-size: 14px; background: transparent !important; padding: 0 18px !important; color: #3a546c; }
.gov-tabs :deep(.el-tabs__item.is-active) { color: #0e74b8 !important; font-weight: 600; background: transparent !important; }
.gov-tabs :deep(.el-tabs__active-bar) { background-color: #0e74b8 !important; height: 2.5px; }
.tab-badge { margin-left: 6px; }
.gov-stats { display: grid; grid-template-columns: repeat(5, 1fr); gap: 12px; margin: 6px 0 18px; }.stat-card { padding: 15px 17px; border: 1px solid #d5e8f2; border-radius: 12px; background: rgba(255, 255, 255, .66); text-align: left; color: #526a7e; font: inherit; cursor: pointer; }.stat-card:hover,.stat-card.active { border-color: #9eb6c7; background: #f6fafc; }.stat-card span,.stat-card small { display: block; }.stat-card span { font-size: 12px; }.stat-card strong { display: block; margin: 8px 0 3px; font-size: 24px; color: #1d3b55; }.stat-card small { color: #8299ab; font-size: 11px; }
.gov-panel { padding: 18px 20px 14px; border: 1px solid #d5e8f2; border-radius: 15px; background: rgba(255, 255, 255, .72); }.filters { display: flex; flex-wrap: wrap; align-items: center; gap: 9px; margin-bottom: 12px; }.filters-right { display: flex; align-items: center; gap: 8px; margin-left: auto; flex-wrap: wrap; }
.doc-link { display: flex; align-items: center; gap: 9px; border: 0; background: transparent; color: #1d3b55; text-align: left; font: inherit; cursor: pointer; }.doc-badge { width: 30px; height: 30px; flex: 0 0 30px; display: grid; place-items: center; border-radius: 8px; background: #e9f5fc; color: #526a7e; }.doc-badge.large { width: 38px; height: 38px; flex-basis: 38px; font-size: 18px; }.doc-link strong,.doc-link small { display: block; }.doc-link strong { font-size: 13px; }.doc-link small { margin-top: 3px; color: #8299ab; font-size: 11px; }.doc-link:hover strong { color: #3a546c; }
.state-badge { display: inline-block; padding: 4px 8px; border-radius: 6px; background: #e1f2fa; color: #3a546c; font-size: 11px; white-space: nowrap; }.state-badge.draft { background: #f1eee4; color: #88795e; }.state-badge.in_review { background: #f7edda; color: #97763f; }.state-badge.expired,.state-badge.superseded,.state-badge.archived { background: #f2e8e5; color: #956c61; }
.retrieval-badge { display: inline-flex; align-items: center; gap: 5px; color: #3a546c; font-size: 11px; }.retrieval-badge i { width: 6px; height: 6px; border-radius: 50%; background: currentColor; }.retrieval-badge.off { color: #a0958d; }.date-sep { color: #9eb6c7; }
.pagination-row { display: flex; justify-content: space-between; align-items: center; gap: 10px; margin-top: 14px; color: #8299ab; font-size: 12px; }.table-loading,.empty-ledger { padding: 65px 20px; text-align: center; color: #8299ab; }.table-loading .el-icon { margin-right: 7px; }.empty-ledger > .el-icon { font-size: 36px; color: #9eb6c7; }.empty-ledger h3 { margin: 10px 0 5px; color: #3a546c; }.empty-ledger p { margin: 0; font-size: 12px; }
.drawer-title { display: flex; align-items: center; gap: 10px; font-weight: 700; color: #1d3b55; }.drawer-doc-head { display: flex; align-items: center; gap: 10px; margin-bottom: 15px; }.drawer-doc-head > div:nth-child(2) { min-width: 0; flex: 1; }.drawer-doc-head strong,.drawer-doc-head span { display: block; overflow: hidden; text-overflow: ellipsis; }.drawer-doc-head strong { color: #1d3b55; font-size: 14px; }.drawer-doc-head span { margin-top: 4px; color: #8299ab; font-size: 11px; }
.retrieval-callout { display: flex; align-items: flex-start; gap: 8px; padding: 11px 13px; border-radius: 10px; background: #e9f5fc; color: #3a546c; font-size: 12px; line-height: 1.6; }.retrieval-callout.off { background: #f6ece7; color: #957061; }
.drawer-section { margin-top: 23px; padding-top: 18px; border-top: 1px solid #e1f2fa; }.drawer-section h3 { margin: 0 0 13px; color: #1d3b55; font-size: 14px; }.form-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }.form-grid label { color: #526a7e; font-size: 12px; }.form-grid label.full { grid-column: 1 / -1; }.form-grid .el-input,.form-grid .el-select,.form-grid .el-date-editor { margin-top: 6px; }.full { grid-column: 1 / -1; }.drawer-actions { display: flex; justify-content: flex-end; margin-top: 14px; }.flow-hint { margin: -4px 0 14px; color: #8299ab; font-size: 12px; line-height: 1.6; }.transition-buttons { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }.no-action { color: #8299ab; font-size: 12px; }.dialog-hint { margin: 0 0 12px; color: #526a7e; font-size: 13px; }
.preview-content-box { padding: 16px 18px; border-radius: 10px; border: 1px solid #e1f2fa; background: #fbfcfa; color: #102a43; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 13.5px; line-height: 1.8; max-height: calc(100vh - 260px); overflow-y: auto; }
@media(max-width:1100px){.gov-stats{grid-template-columns:repeat(3,1fr)}}@media(max-width:760px){.gov-page{padding:22px 15px}.gov-stats{grid-template-columns:repeat(2,1fr)}.page-heading{flex-direction:column}.filters-right{margin-left:0}.form-grid{grid-template-columns:1fr}}
</style>
