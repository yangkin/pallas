import test from 'node:test';
import assert from 'node:assert/strict';
import { getAppDualStatus } from '../src/lib/appStatus.ts';
import type { AppSummary } from '../src/api/types.ts';

function baseApp(overrides: Partial<AppSummary> = {}): AppSummary {
  return {
    id: 'app_repair_1',
    name: '设备报修台账',
    type: '日常开发',
    description: '设备报修与派单维修台账',
    favorite: false,
    phase: 'ready',
    source: 'create',
    framework: 'React',
    createdAt: '2026-12-07T10:00:00Z',
    updatedAt: '2026-12-07T12:00:00Z',
    currentVersion: { id: 'ver_3', number: 3, title: 'V3 报修台账上线版', createdAt: '2026-12-07T11:00:00Z' },
    publishedVersionId: 'ver_3',
    publishedVersion: { id: 'ver_3', number: 3, title: 'V3 报修台账上线版', createdAt: '2026-12-07T11:00:00Z' },
    hasUnpublishedChanges: false,
    previewUrl: 'http://127.0.0.1:8083/p/b3/index.html',
    siteUrl: 'http://repair.localhost:8083/',
    hasDraft: false,
    visualEditable: true,
    cloudEnabled: true,
    projectKind: 'template',
    activeTask: null,
    latestTask: null,
    liveHealth: { status: 'unknown', source: 'publish_record', message: '仅有发布记录' },
    ...overrides,
  };
}

test('shows 线上 V3 已发布 (no fake 可用) and 草稿 V4 修改失败 when only publish record exists', () => {
  const dual = getAppDualStatus(
    baseApp({
      phase: 'failed',
      latestTask: {
        id: 'task_fail',
        type: 'modify',
        status: 'FAILED',
        errorMessage: '构建失败',
        createdAt: '2026-12-07T12:00:00Z',
      },
    }),
  );
  assert.equal(dual.live?.label, '线上 V3 已发布');
  assert.equal(dual.live?.tone, 'published');
  assert.equal(dual.liveHealth, null);
  assert.equal(dual.draft?.label, '草稿 V4 修改失败');
  assert.equal(dual.draft?.tone, 'failed');
  assert.equal(dual.hasLiveSite, true);
  assert.equal(dual.hasSeparateDraft, true);
});

test('shows 线上 V3 已发布 + 可用 + 草稿 V4 修改失败 when real runtime health is healthy', () => {
  const dual = getAppDualStatus(
    baseApp({
      projectKind: 'service',
      phase: 'failed',
      liveHealth: { status: 'healthy', source: 'service_runtime', message: '线上服务运行正常' },
      latestTask: {
        id: 'task_fail',
        type: 'modify',
        status: 'FAILED',
        errorMessage: '构建失败',
        createdAt: '2026-12-07T12:00:00Z',
      },
    }),
  );
  assert.equal(dual.live?.label, '线上 V3 已发布');
  assert.equal(dual.liveHealth?.label, '可用');
  assert.equal(dual.liveHealth?.state, 'healthy');
  assert.equal(dual.liveHealth?.tone, 'live');
  assert.equal(dual.draft?.label, '草稿 V4 修改失败');
  assert.equal(dual.draft?.tone, 'failed');
});

test('shows 线上 V3 已发布 + 休眠中 + 草稿 V4 待发布 when real runtime health is sleeping', () => {
  const dual = getAppDualStatus(
    baseApp({
      projectKind: 'service',
      currentVersion: { id: 'ver_4', number: 4, title: 'V4', createdAt: '2026-12-07T12:00:00Z' },
      hasUnpublishedChanges: true,
      liveHealth: { status: 'sleeping', source: 'service_runtime', message: '休眠中' },
    }),
  );
  assert.equal(dual.live?.label, '线上 V3 已发布');
  assert.equal(dual.liveHealth?.label, '休眠中');
  assert.equal(dual.liveHealth?.state, 'sleeping');
  assert.equal(dual.liveHealth?.tone, 'sleeping');
  assert.equal(dual.draft?.label, '草稿 V4 待发布');
});

test('shows 线上 V3 已发布 + 异常 + 草稿 V4 修改失败 when real runtime health is unhealthy', () => {
  const dual = getAppDualStatus(
    baseApp({
      projectKind: 'service',
      phase: 'ready',
      liveHealth: { status: 'unhealthy', source: 'service_runtime', message: '容器退出' },
      latestTask: {
        id: 'task_fail2',
        type: 'modify',
        status: 'FAILED',
        errorMessage: 'TypeScript 校验失败',
        createdAt: '2026-12-07T11:30:00Z',
      },
    }),
  );
  assert.equal(dual.live?.label, '线上 V3 已发布');
  assert.equal(dual.liveHealth?.label, '异常');
  assert.equal(dual.liveHealth?.state, 'unhealthy');
  assert.equal(dual.liveHealth?.tone, 'unhealthy');
  assert.equal(dual.draft?.label, '草稿 V4 修改失败');
});

test('derives real health from service summary fallback when liveHealth is omitted', () => {
  const runningDual = getAppDualStatus(
    baseApp({
      projectKind: 'service',
      liveHealth: undefined,
      service: {
        runtime: 'node',
        framework: 'express',
        status: 'running',
        liveReady: true,
        port: 3000,
        provider: 'local',
        pgEnabled: false,
        pvcEnabled: false,
        idleSleepMin: 30,
      },
    }),
  );
  assert.equal(runningDual.live?.label, '线上 V3 已发布');
  assert.equal(runningDual.liveHealth?.label, '可用');

  const sleepingDual = getAppDualStatus(
    baseApp({
      projectKind: 'service',
      liveHealth: undefined,
      service: {
        runtime: 'node',
        framework: 'express',
        status: 'sleeping',
        liveReady: false,
        port: 3000,
        provider: 'local',
        pgEnabled: false,
        pvcEnabled: false,
        idleSleepMin: 30,
      },
    }),
  );
  assert.equal(sleepingDual.liveHealth?.label, '休眠中');

  const failedDual = getAppDualStatus(
    baseApp({
      projectKind: 'service',
      liveHealth: undefined,
      service: {
        runtime: 'node',
        framework: 'express',
        status: 'failed',
        liveReady: false,
        lastError: 'OOMKilled',
        port: 3000,
        provider: 'local',
        pgEnabled: false,
        pvcEnabled: false,
        idleSleepMin: 30,
      },
    }),
  );
  assert.equal(failedDual.liveHealth?.label, '异常');
});

test('shows BOTH 线上 V3 已发布 and 草稿 V4 修改失败 when phase stays ready but latest modify task FAILED', () => {
  const dual = getAppDualStatus(
    baseApp({
      phase: 'ready',
      latestTask: {
        id: 'task_fail2',
        type: 'modify',
        status: 'FAILED',
        errorMessage: 'TypeScript 校验失败',
        createdAt: '2026-12-07T11:30:00Z',
      },
    }),
  );
  assert.equal(dual.live?.label, '线上 V3 已发布');
  assert.equal(dual.liveHealth, null);
  assert.equal(dual.draft?.label, '草稿 V4 修改失败');
  assert.equal(dual.draft?.tone, 'failed');
});

test('shows BOTH 线上 V3 已发布 and V4 待审批 when V4 publish review is pending', () => {
  const dual = getAppDualStatus(
    baseApp({
      currentVersion: { id: 'ver_4', number: 4, title: 'V4', createdAt: '2026-12-07T12:00:00Z' },
      hasUnpublishedChanges: true,
      pendingPublishRequest: {
        id: 'preq_1',
        versionId: 'ver_4',
        versionNumber: 4,
        status: 'pending',
        createdAt: '2026-12-07T12:05:00Z',
      },
    }),
  );
  assert.equal(dual.live?.label, '线上 V3 已发布');
  assert.equal(dual.liveHealth, null);
  assert.equal(dual.draft?.label, 'V4 待审批');
  assert.equal(dual.draft?.tone, 'pending');
});

test('shows clean single 线上 V3 已发布 without fake health when live and draft are in sync', () => {
  const dual = getAppDualStatus(baseApp({ liveHealth: undefined }));
  assert.equal(dual.live?.label, '线上 V3 已发布');
  assert.equal(dual.liveHealth, null);
  assert.equal(dual.draft, null);
});

test('shows 生成失败 for unpublished app with failed initial generation', () => {
  const dual = getAppDualStatus(
    baseApp({
      phase: 'failed',
      publishedVersionId: null,
      publishedVersion: null,
      currentVersion: null,
      siteUrl: null,
      previewUrl: null,
      liveHealth: null,
    }),
  );
  assert.equal(dual.live, null);
  assert.equal(dual.liveHealth, null);
  assert.equal(dual.draft?.label, '生成失败');
  assert.equal(dual.draft?.tone, 'failed');
});
