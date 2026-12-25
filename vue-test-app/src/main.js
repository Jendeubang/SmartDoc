import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import * as ElementPlusIconsVue from '@element-plus/icons-vue'
import './style.css'
import './styles/smartdoc-design-system.css'
import './styles/morandi-theme.css'
import './styles/morandi-sage-theme.css'
import './styles/smartdoc-cyan-blue-theme.css'
import { initializeSmartDocTheme } from './utils/theme'

initializeSmartDocTheme()

const CHUNK_RELOAD_KEY = 'smartdoc_chunk_reload_at'
window.addEventListener('vite:preloadError', (event) => {
  const lastAttempt = Number(sessionStorage.getItem(CHUNK_RELOAD_KEY) || 0)
  const now = Date.now()
  if (now - lastAttempt > 10000) {
    event.preventDefault()
    sessionStorage.setItem(CHUNK_RELOAD_KEY, String(now))
    window.location.reload()
  }
})

const app = createApp(App)

// Register Element Plus icons used by dynamically rendered navigation and tool cards.
for (const [key, component] of Object.entries(ElementPlusIconsVue)) {
  app.component(key, component)
}

app.use(router)
app.use(ElementPlus)
app.mount('#app')
