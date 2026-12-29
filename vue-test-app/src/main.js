import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import {
  Aim, ArrowDown, ArrowLeft, ArrowRight, Bell, Bottom, Briefcase, Brush,
  ChatDotRound, ChatDotSquare, ChatLineRound, ChatLineSquare, Check, CircleCheck,
  CircleClose, Clock, Close, Coin, Collection, CollectionTag, Connection,
  CopyDocument, Cpu, DataAnalysis, DataLine, Delete, Document, DocumentAdd,
  DocumentChecked, DocumentCopy, Download, EditPen, Expand, Files, Fold, Folder,
  FolderAdd, FolderChecked, FolderOpened, Grid, InfoFilled, Key, Link, Loading,
  Lock, MagicStick, Microphone, Minus, Monitor, MoreFilled, OfficeBuilding,
  Operation, Picture, Plus, Position, QuestionFilled, Refresh, RefreshRight,
  Right, Search, Setting, Share, Stamp, SuccessFilled, SwitchButton, Tickets,
  Timer, Top, Trophy, Upload, UploadFilled, User, UserFilled, VideoPlay,
  Warning, WarningFilled
} from '@element-plus/icons-vue'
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

const usedIcons = {
  Aim, ArrowDown, ArrowLeft, ArrowRight, Bell, Bottom, Briefcase, Brush,
  ChatDotRound, ChatDotSquare, ChatLineRound, ChatLineSquare, Check, CircleCheck,
  CircleClose, Clock, Close, Coin, Collection, CollectionTag, Connection,
  CopyDocument, Cpu, DataAnalysis, DataLine, Delete, Document, DocumentAdd,
  DocumentChecked, DocumentCopy, Download, EditPen, Expand, Files, Fold, Folder,
  FolderAdd, FolderChecked, FolderOpened, Grid, InfoFilled, Key, Link, Loading,
  Lock, MagicStick, Microphone, Minus, Monitor, MoreFilled, OfficeBuilding,
  Operation, Picture, Plus, Position, QuestionFilled, Refresh, RefreshRight,
  Right, Search, Setting, Share, Stamp, SuccessFilled, SwitchButton, Tickets,
  Timer, Top, Trophy, Upload, UploadFilled, User, UserFilled, VideoPlay,
  Warning, WarningFilled
}

const app = createApp(App)

// Register only icons referenced by the application so Vite tree-shakes the remaining ~217 icons.
for (const [key, component] of Object.entries(usedIcons)) {
  app.component(key, component)
}

app.use(router)
app.use(ElementPlus)
app.mount('#app')
