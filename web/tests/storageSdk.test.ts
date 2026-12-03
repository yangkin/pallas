import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

test('independent storage SDK works with cloud disabled and sends multipart FormData', async () => {
  const calls: Array<{ url: string; options: { method?: string; body?: unknown; headers?: Record<string, string> } }> = [];
  const window: Record<string, unknown> = {
    __ZHIYE_CLOUD__: { appId: 'app1', api: '/cloud/app1', token: 'token1', cloud: false, storage: true },
  };
  const context = {
    window,
    console,
    Blob,
    FormData,
    ArrayBuffer,
    URL,
    URLSearchParams,
    location: { pathname: '/', search: '', hash: '' },
    fetch: async (url: string, options: { method?: string; body?: unknown; headers?: Record<string, string> }) => {
      calls.push({ url, options });
      return { ok: true, status: 200, text: async () => JSON.stringify({ path: 'uploads/a.txt' }) };
    },
  };
  vm.runInNewContext(readFileSync('public/cloud/sdk.js', 'utf8'), context);
  const zhiye = window.zhiye as {
    storage: { uploadFile: (file: Blob, path: string) => Promise<{ path: string }>; list: () => Promise<unknown> };
    cloud: { appId: string; storage: unknown; db?: unknown };
  };
  assert.equal(zhiye.cloud.appId, 'app1');
  assert.equal(zhiye.cloud.db, undefined);
  assert.equal(zhiye.cloud.storage, zhiye.storage);

  const file = Object.assign(new Blob(['hello']), { name: 'a.txt' });
  assert.equal((await zhiye.storage.uploadFile(file, 'uploads/a.txt')).path, 'uploads/a.txt');
  assert.equal(calls[0].url, '/cloud/app1/storage/upload?path=uploads%2Fa.txt');
  assert.equal(calls[0].options.method, 'POST');
  assert.ok(calls[0].options.body instanceof FormData);
  assert.equal(calls[0].options.headers?.['Content-Type'], undefined);
  await zhiye.storage.list();
  assert.equal(calls[1].url, '/cloud/app1/storage');
});

test('published site storage SDK uses /__zhiye/storage endpoints with X-Zhiye-Request header', async () => {
  const calls: Array<{ url: string; options: { method?: string; body?: unknown; headers?: Record<string, string> } }> = [];
  const window: Record<string, unknown> = {
    __ZHIYE_CLOUD__: { appId: 'app1', api: '/__zhiye', site: true, cloud: false, storage: true },
  };
  const context = {
    window,
    console,
    Blob,
    FormData,
    ArrayBuffer,
    URL,
    URLSearchParams,
    location: { pathname: '/', search: '', hash: '' },
    fetch: async (url: string, options: { method?: string; body?: unknown; headers?: Record<string, string> }) => {
      calls.push({ url, options });
      return {
        ok: true,
        status: 200,
        text: async () => JSON.stringify({ path: 'site/doc.pdf' }),
        blob: async () => new Blob(['pdf']),
      };
    },
  };
  vm.runInNewContext(readFileSync('public/cloud/sdk.js', 'utf8'), context);
  const zhiye = window.zhiye as {
    storage: {
      uploadFile: (file: Blob, path: string) => Promise<{ path: string }>;
      remove: (path: string) => Promise<void>;
      download: (path: string) => Promise<string>;
    };
  };
  const file = Object.assign(new Blob(['pdf']), { name: 'doc.pdf' });
  await zhiye.storage.uploadFile(file, 'site/doc.pdf');
  assert.equal(calls[0].url, '/__zhiye/storage/upload?path=site%2Fdoc.pdf');
  assert.equal(calls[0].options.headers?.['X-Zhiye-Request'], '1');
  await zhiye.storage.remove('site/doc.pdf');
  assert.equal(calls[1].url, '/__zhiye/storage?path=site%2Fdoc.pdf');
  assert.equal(calls[1].options.method, 'DELETE');
  assert.equal(calls[1].options.headers?.['X-Zhiye-Request'], '1');
  const blobUrl = await zhiye.storage.download('site/doc.pdf');
  assert.ok(blobUrl.startsWith('blob:'));
  assert.equal(calls[2].url, '/__zhiye/storage?path=site%2Fdoc.pdf');
});
