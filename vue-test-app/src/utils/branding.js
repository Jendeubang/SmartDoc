import { reactive } from 'vue'
import { brandingApi } from '../api/wecom'

const state = reactive({
  loaded: false,
  brandName: 'SmartDoc',
  subtitle: '企业知识中台',
  pageTitle: 'SmartDoc 企业知识中台',
  logoUrl: '/smartdoc-icon.png',
  edition: 'enterprise'
})

let loadingPromise = null

export function useBranding() {
  if (!state.loaded && !loadingPromise) {
    loadingPromise = brandingApi.get()
      .then(res => {
        const d = res?.data || {}
        if (d.brandName) state.brandName = d.brandName
        if (d.subtitle) state.subtitle = d.subtitle
        if (d.pageTitle) {
          state.pageTitle = d.pageTitle
          document.title = d.pageTitle
        }
        if (d.logoUrl) state.logoUrl = d.logoUrl
        if (d.edition) state.edition = d.edition
        state.loaded = true
      })
      .catch(() => {
        state.loaded = true
      })
  }
  return state
}
