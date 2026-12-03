import test from 'node:test';
import assert from 'node:assert/strict';
import { createUploadWaiter, mergeUniqueAssets, removeSentAssets } from '../src/lib/uploadWaiter.ts';

interface FakeAsset {
  id: string;
  name: string;
}

test('uploadWaiter synchronously reports isUploading before any microtask resolves and waits for in-flight ZIP/image uploads', async () => {
  const waiter = createUploadWaiter<FakeAsset>();
  assert.equal(waiter.isUploading(), false);

  let finishZip!: (v: { uploaded: FakeAsset[]; failed: number }) => void;
  const zipPromise = new Promise<{ uploaded: FakeAsset[]; failed: number }>((resolve) => {
    finishZip = resolve;
  });

  waiter.track(zipPromise);
  // 同步立即可见上传中（即使 React 尚未 re-render pending state）
  assert.equal(waiter.isUploading(), true);

  const waitPromise = waiter.waitAll();
  finishZip({ uploaded: [{ id: 'as_zip1', name: 'frontend.zip' }], failed: 0 });

  const result = await waitPromise;
  assert.equal(result.ok, true);
  assert.equal(result.failed, 0);
  assert.deepEqual(result.uploaded, [{ id: 'as_zip1', name: 'frontend.zip' }]);
  assert.equal(waiter.isUploading(), false);
});

test('uploadWaiter waits for chained uploads added while first batch is still uploading', async () => {
  const waiter = createUploadWaiter<FakeAsset>();
  let finish1!: (v: { uploaded: FakeAsset[]; failed: number }) => void;
  let finish2!: (v: { uploaded: FakeAsset[]; failed: number }) => void;

  waiter.track(new Promise((r) => { finish1 = r; }));
  const waiting = waiter.waitAll();

  // 第一批上传中，用户又拖入一张截图
  waiter.track(new Promise((r) => { finish2 = r; }));

  finish1({ uploaded: [{ id: 'as_1', name: 'ui.png' }], failed: 0 });
  finish2({ uploaded: [{ id: 'as_2', name: 'code.zip' }], failed: 0 });

  const res = await waiting;
  assert.equal(res.ok, true);
  assert.deepEqual(res.uploaded.map((a) => a.id), ['as_1', 'as_2']);
});

test('uploadWaiter signals ok=false when an attachment fails so send aborts instead of sending text without the file', async () => {
  const waiter = createUploadWaiter<FakeAsset>();
  waiter.track(Promise.resolve({ uploaded: [], failed: 1 }));
  const res = await waiter.waitAll();
  assert.equal(res.ok, false);
  assert.equal(res.failed, 1);
});

test('mergeUniqueAssets and removeSentAssets deduplicate and preserve newly added next-turn attachments', () => {
  const merged = mergeUniqueAssets(
    [{ id: 'as_1', name: 'a.png' }],
    [{ id: 'as_1', name: 'a.png' }, { id: 'as_2', name: 'b.zip' }],
  );
  assert.deepEqual(merged.map((x) => x.id), ['as_1', 'as_2']);

  // 假设发送了 as_1, as_2，发送期间用户又预拖入了 as_3：仅移除已发出的 as_1/as_2，保留 as_3
  const remaining = removeSentAssets(
    [{ id: 'as_1', name: 'a.png' }, { id: 'as_2', name: 'b.zip' }, { id: 'as_3', name: 'next.png' }],
    merged,
  );
  assert.deepEqual(remaining.map((x) => x.id), ['as_3']);
});
