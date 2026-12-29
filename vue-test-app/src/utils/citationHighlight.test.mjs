import test from 'node:test'
import assert from 'node:assert/strict'
import { extractHighlightTerms, splitHighlightSegments, renderAnswerSegments } from './citationHighlight.js'

test('extractHighlightTerms extracts Chinese & English terms without stop words', () => {
  const terms = extractHighlightTerms('请问 Spring AI 的年假怎么休？', ['带薪年休假', '休假'])
  assert.ok(terms.includes('带薪年休假'))
  assert.ok(terms.includes('Spring'))
  assert.ok(!terms.includes('请问'))
})

test('splitHighlightSegments highlights matched terms safely without HTML injection', () => {
  const segs = splitHighlightSegments('员工享受带薪年休假5天，需提前审批。', ['带薪年休假', '审批'])
  const hits = segs.filter(s => s.hit).map(s => s.text)
  assert.deepEqual(hits, ['带薪年休假', '审批'])
  assert.equal(segs.map(s => s.text).join(''), '员工享受带薪年休假5天，需提前审批。')
})

test('renderAnswerSegments parses inline [1] and [2] citation markers', () => {
  const segs = renderAnswerSegments('根据制度[1]，年假为5天[2]。')
  assert.equal(segs.length, 5)
  assert.deepEqual(segs[1], { type: 'citation', index: 1, raw: '[1]' })
  assert.deepEqual(segs[3], { type: 'citation', index: 2, raw: '[2]' })
})

test('renderAnswerSegments converts markdown bold, inline code, and headings without raw symbols', () => {
  const segs = renderAnswerSegments('请假超过1天需由**部门负责人和人力资源部**审批[2]；紧急加班可事后**24小时内**补单[3]，详见 `BB-HR-002`。')
  assert.deepEqual(
    segs.filter(s => s.type === 'strong').map(s => s.text),
    ['部门负责人和人力资源部', '24小时内']
  )
  assert.deepEqual(
    segs.filter(s => s.type === 'code').map(s => s.text),
    ['BB-HR-002']
  )
  assert.deepEqual(
    segs.filter(s => s.type === 'citation').map(s => s.index),
    [2, 3]
  )
  assert.ok(segs.every(s => !String(s.text || '').includes('**')))
})
