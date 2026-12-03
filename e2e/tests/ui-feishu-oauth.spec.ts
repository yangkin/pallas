import { test, expect } from '@playwright/test'

test('飞书个人授权保持单弹窗、新标签页，过期后可重建链接', async ({ page }) => {
  let startCount = 0
  let pollStatus = 'pending'
  await page.route('**/api/**', async (route) => {
    const path = new URL(route.request().url()).pathname
    if (path === '/api/meta') return route.fulfill({ json: {
      models: [{ id: 'auto', label: 'Auto' }], modes: ['快速', '适中', '深度'], styles: [],
      limits: { uploadMaxBytes: 10485760, uploadMaxFiles: 5, assetMaxBytes: 10485760 },
      auth: { mode: 'sso', user: { id: 'u1', loginName: 'tester', realName: '测试员' }, admin: false },
      builtinSkills: [], hubSkills: [], fivestar: false,
    } })
    if (path === '/api/tasks/active') return route.fulfill({ json: null })
    if (path === '/api/workspace') return route.fulfill({ json: { id: 'ws-ui', createdAt: new Date().toISOString(), recoveryUrl: null } })
    if (path === '/api/connectors/feishu/oauth/status') return route.fulfill({ json: {
      hasApp: true, connected: false, status: 'app_only', brand: 'feishu', appId: 'cli_test',
      starclawUrl: 'https://example.com/starclaw', canReadBitable: false, canWriteBitable: false,
      canReadWiki: false, canReadDocx: false, canReadSheets: false, canSearchDrive: false,
    } })
    if (path === '/api/connectors/feishu/oauth/device/start') {
      startCount += 1
      return route.fulfill({ json: {
        flowId: `flow-${startCount}`,
        verificationUrl: `https://open.feishu.cn/oauth/verify?flow=${startCount}`,
        userCode: `CODE-${startCount}`,
        interval: 30,
        expiresIn: 600,
        expiresAt: new Date(Date.now() + 600_000).toISOString(),
        requestedScope: 'base:record:read docx:document:readonly offline_access',
        requestedScopeCount: 2,
        discoveredFromApp: true,
        appId: 'cli_test',
        brand: 'feishu',
      } })
    }
    if (path === '/api/connectors/feishu/oauth/device/poll') return route.fulfill({ json: {
      status: pollStatus,
      message: pollStatus === 'pending' ? '等待授权' : '授权链接已过期，请重新获取授权链接',
    } })
    return route.fulfill({ json: [] })
  })
  await page.route('https://open.feishu.cn/oauth/verify**', (route) => route.fulfill({
    contentType: 'text/html',
    body: '<html><body>飞书授权测试页</body></html>',
  }))

  await page.goto('/ecosystem')
  await page.getByRole('button', { name: '添加飞书连接器' }).first().click()
  await page.getByRole('tab', { name: '飞书授权' }).click()
  const dialog = page.getByRole('dialog', { name: '添加飞书连接器' })
  await expect(dialog).toBeVisible()

  const firstPopupPromise = page.waitForEvent('popup')
  await dialog.getByRole('button', { name: '获取飞书授权链接' }).click()
  const firstPopup = await firstPopupPromise
  await expect(firstPopup).toHaveURL(/flow=1$/)
  await expect(page).toHaveURL(/\/ecosystem$/)
  await expect(dialog.getByText('飞书 App ID', { exact: true })).toBeVisible()
  await expect(dialog.getByText('本次申请权限明细（3 项）')).toBeVisible()
  await expect(dialog.getByText('base:record:read', { exact: true })).toBeVisible()
  await expect(dialog.getByText(/第 2 步/)).toHaveCount(0)
  await firstPopup.close()

  const secondPopupPromise = page.waitForEvent('popup')
  await dialog.getByRole('link', { name: '再次打开飞书授权页面' }).click()
  const secondPopup = await secondPopupPromise
  await expect(secondPopup).toHaveURL(/flow=1$/)
  expect(startCount).toBe(1)
  await secondPopup.close()

  pollStatus = 'expired'
  await dialog.getByRole('button', { name: '我已同意，立即检查' }).click()
  await expect(dialog.getByRole('link', { name: '重新获取并打开授权页面' })).toBeVisible()
  const thirdPopupPromise = page.waitForEvent('popup')
  await dialog.getByRole('link', { name: '重新获取并打开授权页面' }).click()
  const thirdPopup = await thirdPopupPromise
  await expect(thirdPopup).toHaveURL(/flow=2$/)
  expect(startCount).toBe(2)
  await thirdPopup.close()
})
