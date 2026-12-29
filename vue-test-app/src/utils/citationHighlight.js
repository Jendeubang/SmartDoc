const STOP_WORDS = new Set([
  '请问', '什么', '怎么', '如何', '哪些', '一下', '可以', '是否', '以及', '关于', '这个', '那个', '我们', '你们', '需要'
])

export function extractHighlightTerms(question = '', expandedKeywords = []) {
  const seen = new Set()
  const add = raw => {
    const t = String(raw || '').trim()
    if (t.length < 2 || t.length > 24 || STOP_WORDS.has(t)) return
    seen.add(t)
  }
  for (const kw of expandedKeywords || []) add(kw)
  const cleaned = String(question || '')
    .replace(/[？?！!。，,、；;：:（）()【】\[\]"'“”‘’\s]+/g, ' ')
    .trim()
  for (const token of cleaned.split(' ')) {
    if (!token) continue
    if (/^[A-Za-z0-9_-]{2,}$/.test(token)) {
      add(token)
    } else if (token.length <= 6) {
      add(token)
    } else {
      // Slide 2-4 char chunks for longer Chinese phrases so document highlights match naturally
      for (let i = 0; i < token.length - 1; i += 2) {
        add(token.slice(i, Math.min(token.length, i + 3)))
      }
    }
  }
  return Array.from(seen).sort((a, b) => b.length - a.length).slice(0, 12)
}

export function splitHighlightSegments(text = '', terms = []) {
  const source = String(text || '')
  if (!source) return []
  const validTerms = (terms || []).filter(t => typeof t === 'string' && t.length >= 2)
  if (!validTerms.length) return [{ text: source, hit: false }]

  const escaped = validTerms.map(t => t.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'))
  const regex = new RegExp(`(${escaped.join('|')})`, 'gi')
  const parts = source.split(regex).filter(Boolean)
  const lowerTerms = new Set(validTerms.map(t => t.toLowerCase()))
  return parts.map(part => ({
    text: part,
    hit: lowerTerms.has(part.toLowerCase())
  }))
}

export function renderAnswerSegments(answerText = '') {
  const source = String(answerText || '')
  if (!source) return []
  const out = []
  const regex = /(^|\n)#{1,4}\s+([^\n]+)|\*\*([^*\n]+?)\*\*|__([^_\n]+?)__|`([^`\n]+?)`|\[(\d{1,2})\]/g
  let lastIndex = 0
  let match
  while ((match = regex.exec(source)) !== null) {
    if (match.index > lastIndex) {
      out.push({ type: 'text', text: source.slice(lastIndex, match.index) })
    }
    if (match[2] !== undefined) {
      if (match[1]) out.push({ type: 'text', text: match[1] })
      out.push({ type: 'strong', text: match[2].trim() })
    } else if (match[3] !== undefined || match[4] !== undefined) {
      out.push({ type: 'strong', text: match[3] ?? match[4] })
    } else if (match[5] !== undefined) {
      out.push({ type: 'code', text: match[5] })
    } else if (match[6] !== undefined) {
      out.push({ type: 'citation', index: Number(match[6]), raw: match[0] })
    }
    lastIndex = regex.lastIndex
  }
  if (lastIndex < source.length) {
    out.push({ type: 'text', text: source.slice(lastIndex) })
  }
  return out
}
