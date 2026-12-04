import test from 'node:test'
import assert from 'node:assert/strict'
import { stepDetail } from '../src/steps.mjs'

test('stepDetail for screenshot returns image detail without raw DOM text dump', () => {
  const res = {
    content: [{ type: 'text', text: '截图（宽屏 1920×1080）\n可见文字（前 1500 字）：\n一大堆纯文字' }],
    details: {
      ok: true,
      image: 'AAAA',
      mimeType: 'image/jpeg',
      device: '宽屏 1920×1080',
      route: '#/overview',
      issues: [],
    },
  }
  const { detail } = stepDetail('/tmp/ws', 'screenshot', { device: 'wide', route: '#/overview' }, null, res, false)
  assert.equal(detail.kind, 'screenshot')
  assert.equal(detail.imageBase64, 'AAAA')
  assert.equal(detail.device, '宽屏 1920×1080')
  assert.equal(detail.route, '#/overview')
  assert.equal('output' in detail, false)
})

test('stepDetail for verify_app forwards smoke screenshot into verify detail', () => {
  const res = {
    content: [{ type: 'text', text: '工程自检全部通过' }],
    details: {
      ok: true,
      checks: [{ name: '冒烟测试', ok: true, durationMs: 420 }],
      screenshotBase64: 'BBBB',
      screenshotMime: 'image/jpeg',
    },
  }
  const { detail, counts } = stepDetail('/tmp/ws', 'verify_app', {}, null, res, false)
  assert.equal(detail.kind, 'verify')
  assert.equal(detail.screenshotBase64, 'BBBB')
  assert.equal(counts, ' · 1/1 通过')
})
