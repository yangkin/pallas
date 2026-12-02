import test from 'node:test';
import assert from 'node:assert/strict';
import {
  executePreviewRefresh,
  isMixedContentPreview,
  resolveMixedPreviewState,
} from '../src/workbench/previewHelpers.ts';

test('HTTPS + HTTP preview triggers mixed-content UI while same-protocol does not', () => {
  assert.equal(isMixedContentPreview('https:', 'http://sfrwawiljc.pallas.csot.tcl.com/?_zhiye_preview=tok'), true);
  assert.equal(isMixedContentPreview('https:', 'https://pallas.csot.tcl.com/p/b_123/index.html'), false);
  assert.equal(isMixedContentPreview('http:', 'http://demo.localhost:8083/?_zhiye_preview=tok'), false);
  assert.equal(isMixedContentPreview('https:', null), false);
});

test('Mixed-content top Refresh button NEVER invokes window.open and refreshes real status instead', async () => {
  let openCount = 0;
  let probeCount = 0;
  let bumpCount = 0;
  let refreshedStatus = 0;
  const toasts: Array<{ msg: string; tone?: string }> = [];

  await executePreviewRefresh({
    frameSrc: 'http://sfrwawiljc.pallas.csot.tcl.com/?_zhiye_preview=tok',
    mixedContent: true,
    probe: async () => {
      probeCount++;
      return true;
    },
    refreshMixedStatus: async () => {
      refreshedStatus++;
      return resolveMixedPreviewState({ serviceStatus: 'sleeping', previewStatus: 'sleeping', previewReady: false });
    },
    bumpFrame: () => {
      bumpCount++;
    },
    openExternal: () => {
      openCount++;
    },
    notify: (msg, tone) => {
      toasts.push({ msg, tone });
    },
  });

  assert.equal(openCount, 0, '点击顶部刷新绝不能调用 window.open');
  assert.equal(probeCount, 0);
  assert.equal(bumpCount, 0);
  assert.equal(refreshedStatus, 1);
  assert.equal(toasts.length, 1);
  assert.match(toasts[0].msg, /休眠/);
});

test('Non-ready service states NEVER show "服务已启动" and expose truthful actions', () => {
  const building = resolveMixedPreviewState({ serviceStatus: 'building', previewStatus: 'building', previewReady: false });
  assert.equal(building.ready, false);
  assert.doesNotMatch(building.title, /服务已启动/);
  assert.equal(building.primaryAction, 'refresh');
  assert.equal(building.canOpenExternal, false);

  const stopped = resolveMixedPreviewState({ serviceStatus: 'stopped', previewStatus: 'stopped', previewReady: false });
  assert.equal(stopped.ready, false);
  assert.doesNotMatch(stopped.title, /服务已启动/);
  assert.equal(stopped.primaryAction, 'service-tab');
  assert.equal(stopped.canOpenExternal, false);

  const failed = resolveMixedPreviewState({
    serviceStatus: 'failed',
    previewStatus: 'failed',
    previewReady: false,
    lastError: 'K8s 服务启动就绪超时',
  });
  assert.equal(failed.ready, false);
  assert.doesNotMatch(failed.title, /服务已启动/);
  assert.equal(failed.primaryAction, 'service-tab');
  assert.match(failed.errorDetail ?? '', /就绪超时/);

  const sleeping = resolveMixedPreviewState({ serviceStatus: 'sleeping', previewStatus: 'sleeping', previewReady: false });
  assert.equal(sleeping.ready, false);
  assert.doesNotMatch(sleeping.title, /服务已启动/);
  assert.equal(sleeping.primaryAction, 'open');
  assert.equal(sleeping.canOpenExternal, true);

  // 仅当真正 Ready 时才展示就绪态，且需要显式点击打开
  const ready = resolveMixedPreviewState({ serviceStatus: 'running', previewStatus: 'running', previewReady: true });
  assert.equal(ready.ready, true);
  assert.equal(ready.primaryAction, 'open');
  assert.equal(ready.canOpenExternal, true);
});

test('Normal HTTPS static preview iframe refresh behavior does not regress', async () => {
  let openCount = 0;
  let probeCount = 0;
  let bumpCount = 0;
  const toasts: Array<{ msg: string; tone?: string }> = [];

  await executePreviewRefresh({
    frameSrc: 'https://pallas.csot.tcl.com/p/b_123/index.html',
    mixedContent: false,
    probe: async () => {
      probeCount++;
      return true;
    },
    refreshMixedStatus: async () => {
      throw new Error('should not be called for non-mixed preview');
    },
    bumpFrame: () => {
      bumpCount++;
    },
    openExternal: () => {
      openCount++;
    },
    notify: (msg, tone) => {
      toasts.push({ msg, tone });
    },
  });

  assert.equal(openCount, 0);
  assert.equal(probeCount, 1);
  assert.equal(bumpCount, 1);
  assert.equal(toasts[0]?.msg, '预览已刷新。');
});
