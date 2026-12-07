---
name: multi-page-app
description: 多页面内部业务应用的结构：侧边导航 + 列表页 + 详情/编辑页 + hash 路由。需求里有多个功能模块、台账、管理后台、需要在页面之间跳转时使用。
---
# 多页面业务应用

## 路由（只能用 hash 路由）
```tsx
import { HashRouter, Routes, Route, NavLink, Navigate, useNavigate, useParams } from 'react-router'

export default function App() {
  return (
    <HashRouter>
      <Layout>
        <Routes>
          <Route path="/" element={<Navigate to="/dashboard" replace />} />
          <Route path="/dashboard" element={<Dashboard />} />
          <Route path="/devices" element={<DeviceList />} />
          <Route path="/devices/:id" element={<DeviceDetail />} />
          <Route path="*" element={<NotFound />} />
        </Routes>
      </Layout>
    </HashRouter>
  )
}
```
- 预览地址在子路径下，**不要用 BrowserRouter / createBrowserRouter**（会白屏，校验也会失败）。
- 从 `react-router` 导入，不是 `react-router-dom`。

## 目录
- `src/pages/`：每个页面一个文件；`src/components/`：通用组件（Layout、PageHeader、EmptyState、ConfirmButton）；`src/data/`：示例数据；`src/lib/`：纯函数（筛选、统计、格式化）。
- 共享状态（如设备列表）放一个 `src/store.ts`：用 React context 或简单的模块级 store + `useSyncExternalStore`，同步到 localStorage 时**必须封装在 `try / catch` 中降级为内存状态**（工作台沙箱预览禁用同源存储，直接访问会抛 `SecurityError` 白屏）。

## 布局
- **全宽流式布局（严禁外层居中窄盒）**：
  - ✅ 正确：`<div className="flex min-h-screen w-full">` + 左侧 `<aside className="w-56 shrink-0 ...">` 紧贴浏览器左边缘 + 右侧 `<main className="flex-1 min-w-0 w-full px-6 py-6">` 内部直接 `w-full` 铺满至浏览器右边缘（适配 1280px 笔记本、1440px、1920px 办公屏和 2K/4K 大屏，绝无两侧大片空白）。
  - ❌ 严禁：`<div className="mx-auto max-w-[1440px] flex">` 或 `<main className="flex-1"><div className="mx-auto max-w-5xl">` / `max-w-6xl` / `max-w-7xl`（无论是整页居中还是侧边栏贴边但右侧主区缩在中间一小条，都会导致 1920/2K/4K 大屏大片空白，且会被 1920 宽屏校验拦截！）。
  - `< 1024px`（`lg:` 以下）侧边栏自动收起为顶部标题栏 + 抽屉菜单。
- 每个页面顶部：标题 + 一句说明 + 右侧主操作按钮（如「新增设备」），支持 `flex-wrap gap-3` 避免窄屏按钮挤压。
- 列表页：搜索框 + 筛选下拉（`flex-wrap gap-2`）+ 带 `overflow-x-auto` 的表格；表头、状态胶囊、单号、日期与操作列按钮均加 `whitespace-nowrap` 防止被挤成竖排；行操作（查看、编辑、删除）放在最后一列，不要调用浏览器原生 `window.confirm()` / `alert()` / `prompt()`（沙箱预览会静默拦截）。

## 菜单权限与行级数据隔离（RBAC）
当需求涉及「不同菜单给不同员工看」「某些模块所有人都能进但每人只看自己的数据」时，遵循平台服务端强约束 + 前端动态导航：
1. **在 `cloud/policies.json` 声明菜单与表门禁**（由平台接口层强制校验，页面代码绕不过去）：
```json
{
  "menus": [
    { "key": "menu1", "label": "菜单1", "path": "/menu1" },
    { "key": "menu2", "label": "菜单2", "path": "/menu2" },
    { "key": "menu3", "label": "菜单3", "path": "/menu3" }
  ],
  "tables": {
    "m1_items": { "preset": "shared", "allowMenus": ["menu1"] },
    "m2_items": { "preset": "shared", "allowMenus": ["menu2"] },
    "m3_records": { "preset": "own", "allowMenus": ["menu3"] }
  }
}
```
2. **前端严格通过 `window.zhiye.auth.hasMenu(key)` 控制菜单和路由**（**严禁在前端源码中硬编码具体员工姓名或工号**）：
   - 侧边栏只渲染 `hasMenu(item.key)` 为 `true` 的菜单项（本地无 SDK 时可默认全部可见方便静态预览）；
   - 根路由 `/` 自动 `<Navigate to={firstAllowedPath} replace />` 跳转到当前用户第一个有权限的菜单；
   - 每个受保护页面用 `<MenuGuard menuKey="menu1">` 包裹：用户手敲 URL 进入无权路由，或账号尚未分配任何菜单时，展示清晰的 403「暂无访问权限，请联系应用管理员在「访问与登录」中授权」提示卡；
   - 表数据返回 `403`（`MENU_FORBIDDEN`）时直接提示 `error.message`，绝不静默吞错。
