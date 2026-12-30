<template>
  <el-aside :width="collapsed ? '64px' : '244px'" class="smartdoc-sidebar" :class="{ 'is-collapsed': collapsed }">
    <!-- 顶部品牌与快捷图标栏（参考 InfoHub 极简顶栏） -->
    <div class="sb-brand-bar">
      <button
        type="button"
        class="brand-btn"
        :title="collapsed ? 'SmartDoc · 返回新对话' : '返回智能对话首页'"
        @click="$emit('new-chat')"
      >
        <img :src="branding.logoUrl || '/smartdoc-icon.png'" :alt="branding.brandName" class="brand-logo" />
        <span v-if="!collapsed" class="brand-name">{{ branding.brandName }}</span>
      </button>
      <div v-if="!collapsed" class="sb-top-actions">
        <button type="button" class="top-icon-btn" title="发起新对话" @click="$emit('new-chat')">
          <el-icon><MagicStick /></el-icon>
        </button>
        <button type="button" class="top-icon-btn" title="搜索知识库" @click="$emit('navigate', 'knowledge')">
          <el-icon><Search /></el-icon>
        </button>
        <button type="button" class="top-icon-btn" title="收起侧边栏" @click="$emit('toggle-collapse')">
          <el-icon><Fold /></el-icon>
        </button>
      </div>
    </div>

    <div v-if="collapsed" class="sb-expand-wrap">
      <button type="button" class="top-icon-btn" title="展开侧边栏" @click="$emit('toggle-collapse')">
        <el-icon><Expand /></el-icon>
      </button>
    </div>

    <!-- 中部：导航菜单 + 历史对话列表 -->
    <div class="sb-scroll">
      <nav class="nav-list" aria-label="主导航">
        <button
          v-for="item in visiblePrimaryNavItems"
          :key="item.key"
          type="button"
          class="nav-item"
          :class="{ active: active === item.key }"
          :title="collapsed ? item.label : undefined"
          @click="$emit('navigate', item.key)"
        >
          <el-icon class="nav-icon"><component :is="item.icon" /></el-icon>
          <span v-if="!collapsed" class="nav-label">{{ item.label }}</span>
        </button>

        <template v-if="visibleAdminNavItems.length">
          <div class="nav-divider" />
          <button
            v-for="item in visibleAdminNavItems"
            :key="item.key"
            type="button"
            class="nav-item"
            :class="{ active: active === item.key }"
            :title="collapsed ? item.label : undefined"
            @click="$emit('navigate', item.key)"
          >
            <el-icon class="nav-icon"><component :is="item.icon" /></el-icon>
            <span v-if="!collapsed" class="nav-label">{{ item.label }}</span>
          </button>
        </template>
      </nav>

      <!-- InfoHub 风格：导航下方常驻历史对话区 -->
      <div v-if="!collapsed" class="conv-section">
        <div class="conv-divider" />
        <div v-if="!conversations.length" class="conv-empty">暂无对话</div>
        <div v-else class="conv-list">
          <div
            v-for="conv in conversations"
            :key="conv.id"
            class="conv-item"
            :class="{ active: active === 'workbench' && conv.id === activeConversationId }"
            @click="$emit('open-conversation', conv)"
          >
            <el-icon class="conv-icon"><ChatDotRound /></el-icon>
            <span class="conv-title" :title="conv.title || '新对话'">{{ conv.title || '新对话' }}</span>
            <button
              type="button"
              class="conv-del"
              title="删除对话"
              @click.stop="$emit('delete-conversation', conv)"
            >
              <el-icon><Close /></el-icon>
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- 底部固定用户信息栏（参考 InfoHub 头像 + 名称 + 邮箱 + 操作图标） -->
    <div class="sb-bottom">
      <el-dropdown trigger="click" placement="top-start" @command="$emit('user-command', $event)">
        <button type="button" class="user-card" :title="collapsed ? userName : '账号与退出'">
          <el-avatar :size="30" :src="avatar || undefined" class="user-avatar">
            {{ (userName || 'U').charAt(0).toUpperCase() }}
          </el-avatar>
          <div v-if="!collapsed" class="user-meta">
            <span class="user-name">{{ userName }}</span>
            <span v-if="userEmail" class="user-email">{{ userEmail }}</span>
          </div>
          <el-icon v-if="!collapsed" class="user-action-icon"><Setting /></el-icon>
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="profile" icon="User">个人信息与设置</el-dropdown-item>
            <el-dropdown-item command="logout" icon="SwitchButton" class="danger-menu-item">退出登录</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </div>
  </el-aside>
</template>

<script setup>
import { computed } from 'vue'
import { useBranding } from '../../utils/branding'

const branding = useBranding()

const primaryNavItems = [
  { key: 'workbench', label: '智能问答', icon: 'ChatDotRound' },
  { key: 'knowledge', label: '知识库', icon: 'FolderOpened' },
  { key: 'governance', label: '文档治理', icon: 'Stamp' },
  { key: 'chatCapture', label: '群聊沉淀', icon: 'ChatLineSquare' },
  { key: 'toolbox', label: '文档工具箱', icon: 'Briefcase' }
]

const adminNavItems = [
  { key: 'spaces', label: '组织架构', icon: 'OfficeBuilding' },
  { key: 'feedback', label: '问答盲区与FAQ', icon: 'QuestionFilled' },
  { key: 'wecom', label: '企业微信集成', icon: 'ChatDotSquare' },
  { key: 'openapi', label: 'Open API 中台', icon: 'Key' },
  { key: 'monitor', label: '系统监控', icon: 'DataLine' },
  { key: 'audit', label: '日志审计', icon: 'DocumentChecked' },
  { key: 'routing', label: '混合部署路由', icon: 'Connection' }
]

const props = defineProps({
  active: { type: String, default: 'workbench' },
  userName: { type: String, default: 'User' },
  userEmail: { type: String, default: '' },
  avatar: { type: String, default: '' },
  admin: { type: Boolean, default: false },
  allowedPages: { type: Array, default: null },
  collapsed: { type: Boolean, default: false },
  conversations: { type: Array, default: () => [] },
  activeConversationId: { type: String, default: '' }
})

const visiblePrimaryNavItems = computed(() => {
  if (!Array.isArray(props.allowedPages)) return primaryNavItems
  return primaryNavItems.filter(item => props.allowedPages.includes(item.key))
})

const visibleAdminNavItems = computed(() => {
  if (!Array.isArray(props.allowedPages)) return props.admin ? adminNavItems : []
  return adminNavItems.filter(item => props.allowedPages.includes(item.key))
})

defineEmits(['navigate', 'new-chat', 'toggle-collapse', 'open-conversation', 'delete-conversation', 'user-command'])
</script>

<style scoped>
.smartdoc-sidebar {
  height: 100vh;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  background: #fafdfe;
  border-right: 1px solid #e3eef4;
  box-sizing: border-box;
  overflow: hidden;
  transition: width 0.2s cubic-bezier(0.22, 1, 0.36, 1);
  user-select: none;
}

.sb-brand-bar {
  flex: 0 0 auto;
  height: 54px;
  padding: 0 12px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.smartdoc-sidebar.is-collapsed .sb-brand-bar {
  justify-content: center;
  padding: 0 8px;
}

.brand-btn {
  min-width: 0;
  display: inline-flex;
  align-items: center;
  gap: 9px;
  padding: 5px 6px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: #102a43;
  font: inherit;
  font-size: 16px;
  font-weight: 700;
  cursor: pointer;
  transition: background 0.16s ease;
}

.brand-btn:hover {
  background: #e9f5fc;
}

.brand-logo {
  width: 26px;
  height: 26px;
  flex: 0 0 26px;
  border-radius: 7px;
  object-fit: contain;
  display: block;
}

.brand-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  letter-spacing: -0.01em;
}

.sb-top-actions {
  display: flex;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
}

.sb-expand-wrap {
  display: flex;
  justify-content: center;
  padding-bottom: 6px;
}

.top-icon-btn {
  width: 28px;
  height: 28px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: #526a7e;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 15px;
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease;
}

.top-icon-btn:hover {
  background: #e9f5fc;
  color: #0e74b8;
}

.sb-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  padding: 4px 10px 12px;
}

.sb-scroll::-webkit-scrollbar {
  width: 4px;
}

.sb-scroll::-webkit-scrollbar-thumb {
  background: transparent;
  border-radius: 4px;
}

.sb-scroll:hover::-webkit-scrollbar-thumb {
  background: #cde1ec;
}

.nav-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.nav-item {
  position: relative;
  width: 100%;
  height: 36px;
  padding: 0 10px;
  border: 0;
  border-radius: 8px;
  display: flex;
  align-items: center;
  gap: 10px;
  background: transparent;
  color: #385066;
  font: inherit;
  font-size: 13.5px;
  font-weight: 500;
  text-align: left;
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease;
}

.smartdoc-sidebar.is-collapsed .nav-item {
  justify-content: center;
  padding: 0;
}

.nav-icon {
  flex: 0 0 auto;
  font-size: 16px;
  color: #647f94;
  transition: color 0.15s ease;
}

.nav-label {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.nav-item:hover {
  background: #eef7fc;
  color: #0b5e96;
}

.nav-item.active {
  background: #e9f5fc;
  color: #0b5e96;
  font-weight: 600;
}

.smartdoc-sidebar:not(.is-collapsed) .nav-item.active::before {
  content: "";
  position: absolute;
  left: 0;
  top: 7px;
  bottom: 7px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: linear-gradient(180deg, #0e74b8 0%, #06b6d4 100%);
}

.nav-item.active .nav-icon {
  color: #0e74b8;
}

.nav-divider {
  height: 1px;
  margin: 8px 6px;
  background: #e3eef4;
}

.conv-section {
  margin-top: 8px;
}

.conv-divider {
  height: 1px;
  margin: 4px 6px 10px;
  background: #e3eef4;
}

.conv-empty {
  padding: 20px 8px;
  text-align: center;
  font-size: 12.5px;
  color: #8299ab;
}

.conv-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.conv-item {
  height: 34px;
  padding: 0 8px 0 10px;
  border-radius: 8px;
  display: flex;
  align-items: center;
  gap: 8px;
  color: #4a6277;
  font-size: 13px;
  cursor: pointer;
  transition: background 0.14s ease, color 0.14s ease;
}

.conv-item:hover {
  background: #eef7fc;
  color: #102a43;
}

.conv-item.active {
  background: #e9f5fc;
  color: #0b5e96;
  font-weight: 600;
}

.conv-icon {
  flex: 0 0 auto;
  font-size: 14px;
  color: #7c95a8;
}

.conv-item.active .conv-icon {
  color: #0e74b8;
}

.conv-title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.conv-del {
  flex: 0 0 auto;
  width: 22px;
  height: 22px;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: #8299ab;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  opacity: 0;
  cursor: pointer;
  transition: opacity 0.14s ease, background 0.14s ease, color 0.14s ease;
}

.conv-item:hover .conv-del,
.conv-item.active .conv-del {
  opacity: 1;
}

.conv-del:hover {
  background: #fcebec;
  color: #c84b55;
}

.sb-bottom {
  flex: 0 0 auto;
  padding: 10px 10px 12px;
  border-top: 1px solid #e3eef4;
  background: #fafdfe;
}

.sb-bottom :deep(.el-dropdown) {
  width: 100%;
  display: block;
}

.user-card {
  width: 100%;
  padding: 6px 8px;
  border: 0;
  border-radius: 9px;
  display: flex;
  align-items: center;
  gap: 10px;
  background: transparent;
  color: #102a43;
  cursor: pointer;
  text-align: left;
  transition: background 0.15s ease;
}

.smartdoc-sidebar.is-collapsed .user-card {
  justify-content: center;
  padding: 6px 0;
}

.user-card:hover {
  background: #eef7fc;
}

.user-avatar {
  flex: 0 0 auto;
  background: linear-gradient(135deg, #0e74b8 0%, #06b6d4 100%);
  color: #ffffff;
  font-size: 13px;
  font-weight: 700;
}

.user-meta {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.user-name {
  font-size: 13px;
  font-weight: 600;
  color: #102a43;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-email {
  font-size: 11px;
  color: #8299ab;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-action-icon {
  flex: 0 0 auto;
  font-size: 15px;
  color: #6e879b;
}

.danger-menu-item {
  color: var(--smartdoc-danger, #c44e47) !important;
}
</style>
