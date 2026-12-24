<template>
  <router-view v-slot="{ Component, route: viewRoute }">
    <Transition name="page-switch" mode="out-in">
      <component :is="Component" :key="viewRoute.path" />
    </Transition>
  </router-view>

  <GlobalAiAssistant v-if="showAiAssistant" />
</template>

<script setup>
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import GlobalAiAssistant from './views/components/GlobalAiAssistant.vue'

const route = useRoute()

// 判断当前是否应该显示 AI 助理
const showAiAssistant = computed(() => {
  // 如果路由还没加载好，先不显示
  if (!route.path) return false

  // 定义不需要显示 AI 的黑名单路径
  // 设置页应保持独立：避免全局 AI 助理在加载个人资料、模型配置时额外发起
  // 会话/模型请求，造成设置页被无关的鉴权或限流提示干扰。
  const hiddenPaths = [
    '/login', '/register', '/auth', '/editor', '/morandi-preview',
    '/profile', '/ai-settings', '/dashboard', '/knowledge', '/governance',
    '/audit', '/aiops', '/hybrid-routing', '/toolbox'
  ]

  // 如果当前路径包含在黑名单里，就不显示
  const isHidden = hiddenPaths.some(path => route.path.startsWith(path))

  return !isHidden
})
</script>

<style>
.page-switch-enter-active {
  transition:
    opacity .22s cubic-bezier(.22, 1, .36, 1),
    transform .24s cubic-bezier(.22, 1, .36, 1);
  will-change: opacity, transform;
}

.page-switch-leave-active {
  transition:
    opacity .14s ease-in,
    transform .16s ease-in;
  will-change: opacity, transform;
}

.page-switch-enter-from {
  opacity: 0;
  transform: translate3d(12px, 0, 0);
}

.page-switch-leave-to {
  opacity: 0;
  transform: translate3d(-7px, 0, 0);
}

@media (prefers-reduced-motion: reduce) {
  .page-switch-enter-active,
  .page-switch-leave-active {
    transition-duration: .01ms;
  }
}
</style>
