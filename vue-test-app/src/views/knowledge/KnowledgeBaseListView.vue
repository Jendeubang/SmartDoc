<template>
  <AppShell active="knowledge">
    <div class="kb-page">
      <header class="kb-header">
        <div>
          <h1><el-icon><FolderOpened /></el-icon>知识库</h1>
          <p>管理和组织您的知识库，支持文档型和问答型知识库</p>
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
        <div class="all-indicator"><el-icon><Collection /></el-icon><span>全部知识库</span><b>{{ filteredKbs.length }}</b></div>
        <el-input v-model="search" class="kb-search" placeholder="搜索知识库" clearable>
          <template #prefix><el-icon><Search /></el-icon></template>
        </el-input>
      </div>

      <div class="kb-group-title"><span>全部</span><em>{{ filteredKbs.length }}</em></div>

      <div v-loading="loading" class="kb-grid-wrap">
        <div v-if="!loading && !filteredKbs.length" class="kb-empty">
          <el-icon><FolderOpened /></el-icon>
          <h3>还没有知识库</h3>
          <p>新建一个知识库，把文档整理成可问答的知识范围。</p>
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
                      <el-dropdown-item v-if="kb.canManage" command="edit" icon="EditPen">编辑设置</el-dropdown-item>
                      <el-dropdown-item v-if="kb.canManage && kb.id !== 'default'" command="delete" icon="Delete">删除知识库</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </span>
            </div>
            <h2>{{ kb.name }}</h2>
            <p class="kb-desc">{{ kb.description || '暂无描述' }}</p>
            <div class="kb-card-footer">
              <span class="doc-count"><el-icon><Document /></el-icon>{{ kb.documentCount || 0 }} 个文档</span>
              <span class="sensitivity-dot" :class="kb.sensitivityLevel">{{ levelLabel(kb.sensitivityLevel) }}</span>
            </div>
          </article>
        </div>
      </div>
    </div>

    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑知识库' : '新建知识库'" width="540px" destroy-on-close>
      <el-form label-position="top" class="kb-form">
        <el-form-item label="知识库名称" required>
          <el-input v-model="form.name" maxlength="128" placeholder="例如：产品知识库、研发规范库" />
        </el-form-item>
        <el-form-item label="简介">
          <el-input v-model="form.description" type="textarea" :rows="3" maxlength="500" placeholder="说明这个知识库收录什么内容" />
        </el-form-item>
        <div class="form-grid">
          <el-form-item label="可见范围">
            <el-select v-model="form.visibility" style="width:100%">
              <el-option label="仅自己可见" value="PRIVATE" />
              <el-option label="所有登录用户可见" value="ORGANIZATION" />
            </el-select>
          </el-form-item>
          <el-form-item label="密级">
            <el-select v-model="form.sensitivityLevel" style="width:100%">
              <el-option v-for="level in levels" :key="level.value" :label="level.label" :value="level.value" />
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
import { kbApi } from '../../api/knowledge'

const router = useRouter()
const kbs = ref([])
const loading = ref(false)
const search = ref('')
const sort = ref('updated')
const dialogVisible = ref(false)
const saving = ref(false)
const editingId = ref('')
const originalLevel = ref('')
const form = ref({ name: '', description: '', visibility: 'PRIVATE', sensitivityLevel: 'INTERNAL', reviewRequired: false })
const levels = [
  { value: 'PUBLIC', label: '公开 · 可使用云端' },
  { value: 'INTERNAL', label: '内部 · 默认可使用云端' },
  { value: 'SENSITIVE', label: '敏感 · 仅本地' },
  { value: 'RESTRICTED', label: '机密 · 仅本地' }
]
const levelMap = { PUBLIC: '公开', INTERNAL: '内部', SENSITIVE: '敏感', RESTRICTED: '机密' }
const levelLabel = level => levelMap[level] || '内部'

const filteredKbs = computed(() => {
  const keyword = search.value.trim().toLowerCase()
  const list = kbs.value.filter(kb => !keyword || `${kb.name || ''} ${kb.description || ''}`.toLowerCase().includes(keyword))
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
onMounted(load)

const openCreate = () => {
  editingId.value = ''
  originalLevel.value = ''
  form.value = { name: '', description: '', visibility: 'PRIVATE', sensitivityLevel: 'INTERNAL', reviewRequired: false }
  dialogVisible.value = true
}

const openEdit = kb => {
  editingId.value = kb.id
  originalLevel.value = kb.sensitivityLevel || 'INTERNAL'
  form.value = {
    name: kb.name || '', description: kb.description || '',
    visibility: kb.visibility || 'PRIVATE', sensitivityLevel: kb.sensitivityLevel || 'INTERNAL',
    reviewRequired: Boolean(kb.reviewRequired)
  }
  dialogVisible.value = true
}

const save = async () => {
  if (!form.value.name.trim()) { ElMessage.warning('请填写知识库名称'); return }
  saving.value = true
  try {
    const res = editingId.value ? await kbApi.update(editingId.value, form.value) : await kbApi.create(form.value)
    ElMessage.success(editingId.value ? '知识库已更新' : '知识库已创建')
    dialogVisible.value = false
    await load()
    if (res?.data?.id) router.push(`/knowledge/${res.data.id}`)
  } finally { saving.value = false }
}

const commandHandler = async (command, kb) => {
  if (command === 'edit') openEdit(kb)
  if (command === 'delete') {
    try {
      await ElMessageBox.confirm(`删除知识库“${kb.name}”？其中的文档不会被删除，会移入默认知识库。`, '删除知识库', { type: 'warning' })
      await kbApi.remove(kb.id)
      ElMessage.success('知识库已删除，文档已移入默认知识库')
      await load()
    } catch (_) { /* cancelled */ }
  }
}
const handleCommand = (command, kb) => commandHandler(command, kb)
const openDetail = kb => router.push(`/knowledge/${kb.id}`)
</script>

<style scoped>
.kb-page { max-width: 1540px; margin: 0 auto; padding: 34px 42px 48px; color: var(--smartdoc-text, #344038); }
.kb-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 24px; }
.kb-header h1 { display: flex; align-items: center; gap: 12px; margin: 0; font-size: 29px; letter-spacing: .01em; color: #303c34; }
.kb-header h1 .el-icon { font-size: 30px; color: #455c4a; }
.kb-header p { margin: 8px 0 0; color: #869288; font-size: 13px; }
.header-actions { display: flex; align-items: center; gap: 10px; }
.sort-select { width: 160px; }
.new-kb-button { color: #53705b; border-color: #b9c8b9; background: rgba(255, 253, 249, .72); }
.new-kb-button:hover { color: #3e5b45; border-color: #7f9f82; background: #f6faf2; }
.kb-toolbar { display: flex; justify-content: space-between; align-items: center; margin-top: 25px; padding: 9px 0 14px; border-bottom: 1px solid rgba(195, 205, 193, .5); }
.all-indicator { display: flex; align-items: center; gap: 7px; color: #7b897d; font-size: 13px; }
.all-indicator b { display: inline-grid; place-items: center; min-width: 22px; padding: 2px 5px; border-radius: 6px; background: rgba(220, 229, 217, .7); color: #59705a; font-size: 11px; }
.kb-search { width: 210px; }
.kb-group-title { display: flex; align-items: center; gap: 8px; margin: 18px 0 14px; color: #536256; font-size: 13px; font-weight: 700; }
.kb-group-title em { font-style: normal; color: #9ba69c; font-weight: 400; }
.kb-grid-wrap { min-height: 230px; }
.kb-grid { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 16px; }
.kb-card { position: relative; min-height: 158px; padding: 16px 17px 13px; border: 1px solid rgba(205, 215, 205, .8); border-radius: 10px; background: rgba(255, 253, 249, .78); cursor: pointer; box-shadow: 0 3px 12px rgba(91, 108, 92, .035); transition: .18s ease; display: flex; flex-direction: column; }
.kb-card:hover { transform: translateY(-2px); border-color: #b1c3b0; background: #fffefa; box-shadow: 0 10px 24px rgba(92, 111, 95, .09); }
.kb-card-top { display: flex; justify-content: space-between; align-items: flex-start; }
.kb-card-icon { width: 26px; height: 27px; display: grid; place-items: center; border: 1px solid #d1dccd; border-radius: 7px; color: #6d836a; background: #f4f8f0; font-size: 14px; }
.card-more { border: 0; background: transparent; color: #a0ac9f; padding: 2px 3px; cursor: pointer; font-size: 17px; }
.card-more:hover { color: #5e745f; }
.kb-card h2 { margin: 10px 0 0; color: #3f4e43; font-size: 14px; font-weight: 700; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.kb-desc { flex: 1; margin: 7px 0 13px; color: #9aa59a; font-size: 12px; line-height: 1.5; overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
.kb-card-footer { display: flex; align-items: center; justify-content: space-between; gap: 8px; color: #8b998c; font-size: 11px; }
.doc-count { display: inline-flex; align-items: center; gap: 5px; }
.sensitivity-dot { padding: 2px 6px; border-radius: 5px; background: #eef3e9; color: #70866d; font-size: 10px; }
.sensitivity-dot.SENSITIVE, .sensitivity-dot.RESTRICTED { background: #f3e8e4; color: #9c685b; }
.kb-empty { padding: 60px 20px; text-align: center; color: #8e9b90; }
.kb-empty > .el-icon { font-size: 36px; color: #aab9a9; }.kb-empty h3 { margin: 12px 0 6px; color: #596c5c; }.kb-empty p { margin: 0 0 18px; font-size: 13px; }
.form-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }
.review-switch-row { display: flex; align-items: flex-start; justify-content: space-between; width: 100%; gap: 18px; padding: 12px 14px; border-radius: 10px; background: #f7f6ef; }
.review-switch-row strong, .review-switch-row small { display: block; }.review-switch-row strong { color: #506355; font-size: 13px; }.review-switch-row small { margin-top: 4px; color: #8d9a90; font-size: 11px; line-height: 1.6; }
.route-note { margin-top: 4px; }
@media (max-width: 1350px) { .kb-grid { grid-template-columns: repeat(4, minmax(0, 1fr)); } }
@media (max-width: 1050px) { .kb-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
@media (max-width: 800px) { .kb-page { padding: 24px 18px; }.kb-header { flex-direction: column; }.kb-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }.kb-toolbar { align-items: flex-start; gap: 8px; }.kb-search { width: 180px; } }
@media (max-width: 520px) { .kb-grid { grid-template-columns: 1fr; } }
</style>
