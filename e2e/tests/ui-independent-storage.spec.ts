import { test, expect } from '@playwright/test'

test('前端应用一键开通独立文件存储、上传文件且可自由切换导航无回弹', async ({ page }) => {
  let storageEnabled = false
  const files: string[] = []
  await page.route('**/api/**', async (route) => {
    const path = new URL(route.request().url()).pathname
    const method = route.request().method()
    if (path === '/api/meta') return route.fulfill({ json: {
      models: [{ id: 'auto', label: 'Auto' }], modes: ['快速', '适中', '深度'], styles: [],
      limits: { uploadMaxBytes: 10485760, uploadMaxFiles: 5, assetMaxBytes: 20971520 },
      auth: { mode: 'sso', user: { id: 'u1', loginName: 'tester', realName: '测试员' }, admin: false },
      builtinSkills: [], hubSkills: [], fivestar: false,
    } })
    if (path === '/api/tasks/active') return route.fulfill({ json: null })
    if (path === '/api/workspace') return route.fulfill({ json: { id: 'ws-ui', createdAt: new Date().toISOString(), recoveryUrl: null } })
    if (path === '/api/apps/app-storage') return route.fulfill({ json: {
      id: 'app-storage', name: '附件登记', type: '开发网站', prompt: '上传附件', phase: 'ready', projectKind: 'template',
      visible: true, visualEditable: true, createdAt: new Date().toISOString(), updatedAt: new Date().toISOString(),
    } })
    if (path === '/api/apps/app-storage/cloud/storage/enable' && method === 'POST') {
      storageEnabled = true
      return route.fulfill({ json: { storageEnabled, cloudEnabled: false, storagePrefix: 'cloud/app-storage/' } })
    }
    if (path === '/api/apps/app-storage/cloud/storage/disable' && method === 'POST') {
      storageEnabled = false
      return route.fulfill({ json: { storageEnabled, cloudEnabled: false, storagePrefix: 'cloud/app-storage/' } })
    }
    if (path === '/api/apps/app-storage/cloud') return route.fulfill({ json: {
      enabled: false, cloudEnabled: false, status: 'off', schema: null, tables: [], storageEnabled, storagePrefix: 'cloud/app-storage/',
    } })
    if (path === '/api/apps/app-storage/cloud/console/files') {
      if (method === 'POST') {
        files.push('uploads/1-note.txt')
        return route.fulfill({ json: { path: files[0], size: 4, url: '/download' } })
      }
      return route.fulfill({ json: { files } })
    }
    if (path === '/api/apps/app-storage/cloud/console') return route.fulfill({ json: {
      cloudEnabled: false, storageEnabled, tables: [], counts: {}, presets: [], access: 'public',
    } })
    if (path === '/api/apps/app-storage/access') return route.fulfill({ json: {
      level: 'public', members: [], admins: [], ssoAvailable: true, author: null, tablesNeedingLogin: [], sourcesNeedingLogin: [], presets: [],
    } })
    return route.fulfill({ json: [] })
  })

  await page.goto('/apps/app-storage')
  await page.getByRole('tab', { name: '云服务', exact: true }).click()
  await expect(page.getByRole('heading', { name: '按需开通云能力' })).toBeVisible()
  await page.getByRole('button', { name: '立即开通文件存储' }).click()

  await expect(page.getByRole('button', { name: '上传文件', exact: true })).toBeVisible()
  await expect(page.getByText('还没有文件', { exact: true })).toBeVisible()
  await page.getByLabel('选择要上传的文件').setInputFiles({ name: 'note.txt', mimeType: 'text/plain', buffer: Buffer.from('note') })
  await expect(page.getByText('uploads/1-note.txt', { exact: true })).toBeVisible()
  await expect(page.getByRole('switch', { name: '关闭文件存储' })).toHaveAttribute('aria-checked', 'true')

  // 切到访问与登录和数据库均不回弹
  await page.getByRole('button', { name: '访问与登录' }).click()
  await expect(page.getByRole('heading', { name: '谁能打开这个应用' })).toBeVisible()
  await page.getByRole('button', { name: '数据库' }).click()
  await expect(page.getByRole('heading', { name: '尚未开通云数据库' })).toBeVisible()
})

test('托管服务在服务托管内统一管理独立对象存储（无冗余云服务顶栏）', async ({ page }) => {
  let storageEnabled = false
  const files: string[] = []
  await page.route('**/api/**', async (route) => {
    const path = new URL(route.request().url()).pathname
    const method = route.request().method()
    if (path === '/api/meta') return route.fulfill({ json: {
      models: [{ id: 'auto', label: 'Auto' }], modes: ['快速', '适中', '深度'], styles: [],
      limits: { uploadMaxBytes: 10485760, uploadMaxFiles: 5, assetMaxBytes: 20971520 },
      auth: { mode: 'sso', user: { id: 'u1', loginName: 'tester', realName: '测试员' }, admin: false },
      builtinSkills: [], hubSkills: [], fivestar: false,
    } })
    if (path === '/api/tasks/active') return route.fulfill({ json: null })
    if (path === '/api/workspace') return route.fulfill({ json: { id: 'ws-ui', createdAt: new Date().toISOString(), recoveryUrl: null } })
    if (path === '/api/apps/svc-storage') return route.fulfill({ json: {
      id: 'svc-storage', name: '报修服务', type: '全栈应用', prompt: '全栈报修', phase: 'ready', projectKind: 'service',
      visible: true, visualEditable: false, createdAt: new Date().toISOString(), updatedAt: new Date().toISOString(),
      service: { status: 'running', runtime: 'node', framework: 'express' },
    } })
    if (path === '/api/apps/svc-storage/service/status') return route.fulfill({ json: {
      configured: true, status: 'running', runtime: 'node', framework: 'express', port: 8080, healthPath: '/',
      memoryMb: 512, cpuMillicores: 500, idleSleepMin: 2880, pgEnabled: false, pvcEnabled: false, pvcSizeGi: 1,
      envVars: [], updatedAt: new Date().toISOString(),
    } })
    if (path === '/api/apps/svc-storage/service/metrics') return route.fulfill({ json: {} })
    if (path === '/api/apps/svc-storage/cloud/storage/enable' && method === 'POST') {
      storageEnabled = true
      return route.fulfill({ json: { storageEnabled, cloudEnabled: false, storagePrefix: 'cloud/svc-storage/' } })
    }
    if (path === '/api/apps/svc-storage/cloud') return route.fulfill({ json: {
      enabled: false, cloudEnabled: false, status: 'off', schema: null, tables: [], storageEnabled, storagePrefix: 'cloud/svc-storage/',
    } })
    if (path === '/api/apps/svc-storage/cloud/console/files') {
      if (method === 'POST') {
        files.push('uploads/2-spec.pdf')
        return route.fulfill({ json: { path: files[0], size: 12, url: '/download' } })
      }
      return route.fulfill({ json: { files } })
    }
    return route.fulfill({ json: [] })
  })

  await page.goto('/apps/svc-storage')
  await expect(page.getByRole('tab', { name: '云服务', exact: true })).toHaveCount(0)
  await page.getByRole('tab', { name: '服务托管', exact: true }).click()
  await expect(page.getByText('独立对象存储 (S3)')).toBeVisible()
  await page.getByRole('switch', { name: '开启独立对象文件存储' }).click()
  await page.getByRole('button', { name: '管理文件 →' }).click()
  await expect(page.getByText('ZHIYE_STORAGE_API').first()).toBeVisible()
  await page.getByLabel('选择要上传的文件').setInputFiles({ name: 'spec.pdf', mimeType: 'application/pdf', buffer: Buffer.from('%PDF-1.4') })
  await expect(page.getByText('uploads/2-spec.pdf', { exact: true })).toBeVisible()
})
