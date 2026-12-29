<template>
  <AppShell active="knowledge">
    <div class="kb-page">
      <header class="kb-header">
        <div>
          <h1><el-icon><FolderOpened /></el-icon>知识库</h1>
        </div>
        <div class="header-actions">
          <el-select v-model="sort" class="sort-select" aria-label="排序方式">
            <el-option label="排序：最近更新" value="updated" />
            <el-option label="排序：名称" value="name" />
            <el-option label="排序：文档数" value="count" />
          </el-select>
          <el-button class="new-kb-button" @click="openCreate"><el-icon><FolderAdd /></el-icon>新建知识库</el-button>
        </div>
      </header>

      <div class="kb-toolbar">
        <div class="all-indicator">
          <el-icon><Collection /></el-icon>
          <span>我有权访问的知识库</span>
          <b>{{ filteredKbs.length }}</b>
        </div>
        <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;">
          <el-input v-model="search" class="kb-search" placeholder="搜索知识库" clearable>
            <template #prefix><el-icon><Search /></el-icon></template>
          </el-input>
        </div>
      </div>

      <div class="kb-group-title"><span>全部</span><em>{{ filteredKbs.length }}</em></div>

      <div v-loading="loading" class="kb-grid-wrap">
        <div v-if="!loading && !filteredKbs.length" class="kb-empty">
          <el-icon><FolderOpened /></el-icon>
          <h3>还没有知识库</h3>
          <p>新建一个知识库，按企微部门或成员配置权限，整理文档与文件夹。</p>
          <el-button type="primary" plain @click="openCreate">新建知识库</el-button>
        </div>
        <div v-else class="kb-grid">
          <article v-for="kb in filteredKbs" :key="kb.id" class="kb-card" @click="openDetail(kb)">
            <div class="kb-card-top">
              <div class="kb-card-icon"><el-icon><Folder /></el-icon></div>
              <span @click.stop>
                <el-dropdown trigger="click" @command="command => handleCommand(command, kb)">
                  <button type="button" class="card-more" aria-label="更多操作"><el-icon><MoreFilled /></el-icon></button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-if="kb.canManage" command="edit" icon="EditPen">编辑设置与负责人</el-dropdown-item>
                      <el-dropdown-item v-if="kb.canDelete && kb.id !== 'default'" command="delete" icon="Delete">删除知识库</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </span>
            </div>
            <h2>{{ kb.name }} <el-tag v-if="kb.kbType === 'faq'" size="small" type="warning" style="margin-left:6px">FAQ专库</el-tag></h2>
            <p class="kb-desc">{{ kb.description || '' }}</p>
            <div class="kb-perm-row">
              <span class="perm-pill" :class="kb.visibility">{{ kb.permissionSummary || visibilityFallback(kb.visibility) }}</span>
              <span class="owner-pill" :title="`负责人(Owner)：${kb.ownerName || '管理员'}`">负责人：{{ kb.ownerName || '管理员' }}</span>
            </div>
            <div class="kb-card-footer">
              <span class="doc-count"><el-icon><Document /></el-icon>{{ kb.documentCount || 0 }} 个文档</span>
              <span class="sensitivity-dot" :class="kb.sensitivityLevel">{{ levelLabel(kb.sensitivityLevel) }}</span>
            </div>
          </article>
        </div>
      </div>
    </div>

    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑知识库与权限' : '新建知识库'" width="580px" destroy-on-close>
      <el-form label-position="top" class="kb-form">
        <el-form-item label="知识库名称" required>
          <el-input v-model="form.name" maxlength="128" placeholder="例如：公司制度库、研发规范库、生产工艺库" />
        </el-form-item>
        <el-form-item label="简介">
          <el-input v-model="form.description" type="textarea" :rows="2" maxlength="500" placeholder="说明这个知识库收录什么内容" />
        </el-form-item>
        <div class="form-grid">
          <el-form-item label="知识库类型">
            <el-radio-group v-model="form.kbType">
              <el-radio-button label="document">文档型</el-radio-button>
              <el-radio-button label="faq">FAQ 专库</el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="密级">
            <el-select v-model="form.sensitivityLevel" style="width:100%">
              <el-option v-for="level in levels" :key="level.value" :label="level.label" :value="level.value" />
            </el-select>
          </el-form-item>
        </div>

        <el-form-item label="访问权限（与企微通讯录自动联动）">
          <el-radio-group v-model="form.visibility" style="width:100%">
            <el-radio-button label="ORGANIZATION">全员可见</el-radio-button>
            <el-radio-button label="DEPARTMENT">按企微部门 / 成员</el-radio-button>
            <el-radio-button label="PRIVATE">仅管理员/创建者</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <div v-if="form.visibility === 'DEPARTMENT'" class="dept-perm-box">
          <el-form-item label="授权部门（勾选企微通讯录部门，部门调岗自动生效）">
            <el-select v-model="form.deptIds" multiple filterable placeholder="选择允许访问的部门" style="width:100%">
              <el-option v-for="d in departments" :key="d.id" :label="`${d.name}（${d.memberCount || 0}人）`" :value="d.id" />
            </el-select>
          </el-form-item>
          <el-form-item label="额外授权指定成员（可选）">
            <el-select v-model="form.userIds" multiple filterable placeholder="选择额外允许访问的成员" style="width:100%">
              <el-option v-for="u in users" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="String(u.id)" />
            </el-select>
          </el-form-item>
          <el-form-item label="授权角色">
            <el-radio-group v-model="form.grantRole" size="small">
              <el-radio-button label="viewer">只读查看 & 问答</el-radio-button>
              <el-radio-button label="editor">可上传与编辑</el-radio-button>
            </el-radio-group>
          </el-form-item>
        </div>

        <!-- 明确的知识库负责人（Owner）与管理/审核/更新/删除职责分工 -->
        <div class="roles-box">
          <div class="roles-box-head">
            <strong>负责人（Owner）与职责分工</strong>
            <small>明确指定谁管理、谁审核、谁更新、谁可删除（Owner 与系统管理员默认拥有全部权限）</small>
          </div>
          <div class="form-grid">
            <el-form-item label="知识库负责人（Owner）">
              <el-select v-model="form.ownerUserId" filterable placeholder="选择知识库负责人" style="width:100%">
                <el-option v-for="u in users" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="Number(u.id)" />
              </el-select>
            </el-form-item>
            <el-form-item label="管理负责人（配置设置 / 目录 / 授权）">
              <el-select v-model="form.managerUserIds" multiple filterable collapse-tags collapse-tags-tooltip placeholder="留空仅 Owner 与管理员" style="width:100%">
                <el-option v-for="u in users" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="Number(u.id)" />
              </el-select>
            </el-form-item>
          </div>
          <div class="form-grid">
            <el-form-item label="文档审核人（审核发布 / 驳回 / 停用）">
              <el-select v-model="form.reviewerUserIds" multiple filterable collapse-tags collapse-tags-tooltip placeholder="留空由 Owner 与管理员审核" style="width:100%">
                <el-option v-for="u in users" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="Number(u.id)" />
              </el-select>
            </el-form-item>
            <el-form-item label="内容更新人（上传 / 编辑 / 版本更新）">
              <el-select v-model="form.editorUserIds" multiple filterable collapse-tags collapse-tags-tooltip placeholder="选择负责日常更新维护的成员" style="width:100%">
                <el-option v-for="u in users" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="Number(u.id)" />
              </el-select>
            </el-form-item>
          </div>
          <el-form-item label="删除权限人（删除文档 / 删除知识库）" style="margin-bottom:4px;">
            <el-select v-model="form.deleterUserIds" multiple filterable collapse-tags collapse-tags-tooltip placeholder="留空默认仅 Owner 与系统管理员可删除" style="width:100%">
              <el-option v-for="u in users" :key="u.id" :label="`${u.nickname || u.username}${u.deptName ? ' · ' + u.deptName : ''}`" :value="Number(u.id)" />
            </el-select>
          </el-form-item>
        </div>

        <el-form-item>
          <div class="review-switch-row">
            <div><strong>新文档需要审核后发布</strong><small>开启后新上传文档进入草稿，审核通过才会参与检索；关闭时自动发布。</small></div>
            <el-switch v-model="form.reviewRequired" />
          </div>
        </el-form-item>
        <el-alert v-if="editingId && originalLevel && originalLevel !== form.sensitivityLevel" title="修改密级会影响模型路由。若在云端/本地路由之间切换，需要重新建立索引。" type="warning" :closable="false" />
        <el-alert title="敏感和机密知识库只使用本地检索与本地模型，本地服务不可用时直接报错，不会回退云端。" type="info" :closable="false" class="route-note" />
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">{{ editingId ? '保存' : '创建' }}</el-button>
      </template>
    </el-dialog>
  </AppShell>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import AppShell from '../../components/layout/AppShell.vue'
import { deptApi, kbApi } from '../../api/knowledge'

const router = useRouter()
const kbs = ref([])
const departments = ref([])
const users = ref([])
const loading = ref(false)
const search = ref('')
const sort = ref('updated')
const dialogVisible = ref(false)
const saving = ref(false)
const editingId = ref('')
const originalLevel = ref('')
const form = ref({
  name: '', description: '', kbType: 'document', visibility: 'ORGANIZATION',
  sensitivityLevel: 'INTERNAL', reviewRequired: false,
  deptIds: [], userIds: [], grantRole: 'viewer',
  ownerUserId: null, managerUserIds: [], reviewerUserIds: [], editorUserIds: [], deleterUserIds: []
})
const levels = [
  { value: 'PUBLIC', label: '公开 · 可使用云端' },
  { value: 'INTERNAL', label: '内部 · 默认可使用云端' },
  { value: 'SENSITIVE', label: '敏感 · 仅本地' },
  { value: 'RESTRICTED', label: '机密 · 仅本地' }
]
const levelMap = { PUBLIC: '公开', INTERNAL: '内部', SENSITIVE: '敏感', RESTRICTED: '机密' }
const levelLabel = level => levelMap[level] || '内部'
const visibilityFallback = v => ({ ORGANIZATION: '全员可见', DEPARTMENT: '指定部门/成员', PRIVATE: '仅管理员/创建者' }[v] || '全员可见')

const filteredKbs = computed(() => {
  const keyword = search.value.trim().toLowerCase()
  const list = kbs.value.filter(kb => !keyword || `${kb.name || ''} ${kb.description || ''} ${kb.permissionSummary || ''}`.toLowerCase().includes(keyword))
  return [...list].sort((a, b) => {
    if (sort.value === 'name') return String(a.name).localeCompare(String(b.name), 'zh-CN')
    if (sort.value === 'count') return (b.documentCount || 0) - (a.documentCount || 0)
    return new Date(b.updatedAt || 0) - new Date(a.updatedAt || 0)
  })
})

const load = async () => {
  loading.value = true
  try {
    const res = await kbApi.list()
    kbs.value = res.data || []
  } finally { loading.value = false }
}

const loadOrgOptions = async () => {
  const [dRes, uRes] = await Promise.all([
    deptApi.list().catch(() => ({ data: [] })),
    deptApi.users().catch(() => ({ data: [] }))
  ])
  departments.value = dRes.data || []
  users.value = (uRes.data || []).filter(u => u.status === 1)
}

onMounted(async () => {
  await Promise.all([load(), loadOrgOptions()])
})

const openCreate = () => {
  editingId.value = ''
  originalLevel.value = ''
  const currentUid = Number(localStorage.getItem('userId') || 0) || null
  form.value = {
    name: '', description: '', kbType: 'document', visibility: 'ORGANIZATION',
    sensitivityLevel: 'INTERNAL', reviewRequired: false,
    deptIds: [], userIds: [], grantRole: 'viewer',
    ownerUserId: currentUid, managerUserIds: [], reviewerUserIds: [], editorUserIds: [], deleterUserIds: []
  }
  dialogVisible.value = true
}

const openEdit = async kb => {
  editingId.value = kb.id
  originalLevel.value = kb.sensitivityLevel || 'INTERNAL'
  let deptIds = []
  let userIds = []
  let grantRole = 'viewer'
  if (kb.canManage) {
    try {
      const pRes = await kbApi.permissions(kb.id)
      const perms = pRes.data || []
      deptIds = perms.filter(p => p.subjectType === 'DEPT').map(p => String(p.subjectId))
      userIds = perms.filter(p => p.subjectType === 'USER').map(p => String(p.subjectId))
      if (perms.some(p => p.role === 'editor')) grantRole = 'editor'
    } catch (_) { /* ignore */ }
  }
  form.value = {
    name: kb.name || '', description: kb.description || '', kbType: kb.kbType || 'document',
    visibility: kb.visibility || 'ORGANIZATION', sensitivityLevel: kb.sensitivityLevel || 'INTERNAL',
    reviewRequired: Boolean(kb.reviewRequired), deptIds, userIds, grantRole,
    ownerUserId: kb.ownerUserId ? Number(kb.ownerUserId) : null,
    managerUserIds: (kb.managerUserIds || []).map(Number),
    reviewerUserIds: (kb.reviewerUserIds || []).map(Number),
    editorUserIds: (kb.editorUserIds || []).map(Number),
    deleterUserIds: (kb.deleterUserIds || []).map(Number)
  }
  dialogVisible.value = true
}

const save = async () => {
  if (!form.value.name.trim()) { ElMessage.warning('请填写知识库名称'); return }
  if (form.value.visibility === 'DEPARTMENT' && !form.value.deptIds.length && !form.value.userIds.length) {
    ElMessage.warning('请至少勾选一个部门或成员，或切换为「全员可见 / 仅管理员」')
    return
  }
  saving.value = true
  try {
    const basePayload = {
      name: form.value.name,
      description: form.value.description,
      kbType: form.value.kbType,
      visibility: form.value.visibility,
      sensitivityLevel: form.value.sensitivityLevel,
      reviewRequired: form.value.reviewRequired,
      ownerUserId: form.value.ownerUserId,
      managerUserIds: form.value.managerUserIds,
      reviewerUserIds: form.value.reviewerUserIds,
      editorUserIds: form.value.editorUserIds,
      deleterUserIds: form.value.deleterUserIds
    }
    const res = editingId.value ? await kbApi.update(editingId.value, basePayload) : await kbApi.create(basePayload)
    const targetId = editingId.value || res?.data?.id
    if (targetId) {
      const permissions = [
        ...form.value.deptIds.map(id => ({ subjectType: 'DEPT', subjectId: id, role: form.value.grantRole })),
        ...form.value.userIds.map(id => ({ subjectType: 'USER', subjectId: id, role: form.value.grantRole }))
      ]
      await kbApi.savePermissionsBatch(targetId, { visibility: form.value.visibility, permissions })
    }
    ElMessage.success(editingId.value ? '知识库与权限已更新' : '知识库已创建')
    dialogVisible.value = false
    await load()
    if (!editingId.value && targetId) router.push(`/knowledge/${targetId}`)
  } finally { saving.value = false }
}

const commandHandler = async (command, kb) => {
  if (command === 'edit') openEdit(kb)
  if (command === 'delete') {
    try {
      await ElMessageBox.confirm(`删除知识库“${kb.name}”？其中的文档不会被删除，将自动移至其他可用知识库。`, '删除知识库', { type: 'warning' })
      await kbApi.remove(kb.id)
      ElMessage.success('知识库已删除，文档已迁移至其他可用知识库')
      await load()
    } catch (_) { /* cancelled */ }
  }
}
const handleCommand = (command, kb) => commandHandler(command, kb)
const openDetail = kb => router.push(`/knowledge/${kb.id}`)
</script>

<style scoped>
.kb-page { max-width: 1540px; margin: 0 auto; padding: 34px 42px 48px; color: var(--smartdoc-text, #102a43); }
.kb-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 24px; }
.kb-header h1 { display: flex; align-items: center; gap: 12px; margin: 0; font-size: 29px; letter-spacing: .01em; color: #102a43; }
.kb-header h1 .el-icon { font-size: 30px; color: #0e74b8; }
.kb-header p { margin: 8px 0 0; color: #526a7e; font-size: 13px; }
.header-actions { display: flex; align-items: center; gap: 10px; }
.sort-select { width: 160px; }
.new-kb-button { color: #ffffff; border-color: #0e74b8; background: #0e74b8; }
.new-kb-button:hover { color: #ffffff; border-color: #0a5e96; background: #0a5e96; }
.kb-toolbar { display: flex; justify-content: space-between; align-items: center; margin-top: 25px; padding: 9px 0 14px; border-bottom: 1px solid #e3eef4; }
.all-indicator { display: flex; align-items: center; gap: 7px; color: #526a7e; font-size: 13px; }
.all-indicator b { display: inline-grid; place-items: center; min-width: 22px; padding: 2px 5px; border-radius: 6px; background: #e9f5fc; color: #0b5e96; font-size: 11px; }
.kb-search { width: 230px; }
.kb-group-title { display: flex; align-items: center; gap: 8px; margin: 18px 0 14px; color: #243b53; font-size: 13px; font-weight: 700; }
.kb-group-title em { font-style: normal; color: #8299ab; font-weight: 400; }
.kb-grid-wrap { min-height: 230px; }
.kb-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 16px; }
.kb-card { position: relative; min-height: 170px; padding: 16px 17px 13px; border: 1px solid #e3eef4; border-radius: 12px; background: #ffffff; cursor: pointer; box-shadow: 0 2px 10px rgba(14, 116, 184, 0.04); transition: .18s ease; display: flex; flex-direction: column; }
.kb-card:hover { transform: translateY(-2px); border-color: #9ed6ea; background: #ffffff; box-shadow: 0 10px 24px rgba(14, 116, 184, 0.08); }
.kb-card-top { display: flex; justify-content: space-between; align-items: flex-start; }
.kb-card-icon { width: 28px; height: 28px; display: grid; place-items: center; border: 1px solid #d2ebf7; border-radius: 8px; color: #0e74b8; background: #e9f5fc; font-size: 14px; }
.card-more { border: 0; background: transparent; color: #8299ab; padding: 2px 3px; cursor: pointer; font-size: 17px; }
.card-more:hover { color: #0e74b8; }
.kb-card h2 { margin: 10px 0 0; color: #102a43; font-size: 15px; font-weight: 700; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.kb-desc { flex: 1; margin: 7px 0 10px; color: #526a7e; font-size: 12px; line-height: 1.5; overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
.kb-perm-row { margin-bottom: 10px; display: flex; flex-wrap: wrap; gap: 6px; align-items: center; }
.perm-pill { display: inline-block; max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; padding: 2px 8px; border-radius: 999px; font-size: 11px; background: #e6f6fb; color: #0b6a8e; }
.owner-pill { display: inline-block; max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; padding: 2px 8px; border-radius: 999px; font-size: 11px; background: #f5fbfd; border: 1px solid #e3eef4; color: #526a7e; }
.roles-box { padding: 12px 14px 6px; margin-bottom: 14px; border-radius: 10px; background: #f5fbfd; border: 1px solid #dcecf4; }
.roles-box-head { margin-bottom: 10px; }
.roles-box-head strong { display: block; font-size: 13px; color: #102a43; }
.roles-box-head small { display: block; margin-top: 2px; font-size: 11px; color: #526a7e; }
.perm-pill.DEPARTMENT { background: #edf4f8; color: #2f536c; }
.perm-pill.PRIVATE { background: #f6edf0; color: #8c4b58; }
.kb-card-footer { display: flex; align-items: center; justify-content: space-between; gap: 8px; color: #8299ab; font-size: 11px; }
.doc-count { display: inline-flex; align-items: center; gap: 5px; }
.sensitivity-dot { padding: 2px 6px; border-radius: 5px; background: #eef6fa; color: #3c6582; font-size: 10px; }
.sensitivity-dot.SENSITIVE, .sensitivity-dot.RESTRICTED { background: #fdf0ee; color: #b54747; }
.kb-empty { padding: 60px 20px; text-align: center; color: #8299ab; }
.kb-empty > .el-icon { font-size: 36px; color: #9ed6ea; }.kb-empty h3 { margin: 12px 0 6px; color: #102a43; }.kb-empty p { margin: 0 0 18px; font-size: 13px; }
.form-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }
.dept-perm-box { padding: 12px 14px 4px; margin-bottom: 14px; border-radius: 10px; background: #f5fbfd; border: 1px solid #dcecf4; }
.review-switch-row { display: flex; align-items: flex-start; justify-content: space-between; width: 100%; gap: 18px; padding: 12px 14px; border-radius: 10px; background: #f5fbfd; border: 1px solid #dcecf4; }
.review-switch-row strong, .review-switch-row small { display: block; }.review-switch-row strong { color: #102a43; font-size: 13px; }.review-switch-row small { margin-top: 4px; color: #526a7e; font-size: 11px; line-height: 1.6; }
.route-note { margin-top: 4px; }
@media (max-width: 1250px) { .kb-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
@media (max-width: 850px) { .kb-page { padding: 24px 18px; }.kb-header { flex-direction: column; }.kb-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }.kb-toolbar { align-items: flex-start; gap: 8px; } }
@media (max-width: 520px) { .kb-grid { grid-template-columns: 1fr; } }
</style>
