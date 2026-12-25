import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { sha256BytesFallback, computeFileSha256 } from './fileHash.js'

test('sha256BytesFallback matches Node crypto SHA-256 for empty, ASCII, and UTF-8 Chinese text', () => {
  const samples = ['', 'SmartDoc Enterprise KB', '企业微信知识库报销管理规定 2026\n第二条 差旅标准']
  for (const s of samples) {
    const bytes = new TextEncoder().encode(s)
    const expected = createHash('sha256').update(bytes).digest('hex')
    assert.equal(sha256BytesFallback(bytes), expected)
  }
})

test('computeFileSha256 works on Blob-like object', async () => {
  const text = 'hello smartdoc sha256 dedupe'
  const expected = createHash('sha256').update(text).digest('hex')
  const fakeFile = {
    async arrayBuffer() {
      return new TextEncoder().encode(text).buffer
    }
  }
  assert.equal(await computeFileSha256(fakeFile), expected)
})
