import type { AccessLevel, CloudPreset } from '../api/client';

export interface EffectiveTablePolicy {
  /** 面向用户的表权限主标签（结合应用整站门禁，避免已开 SSO 时仍误导为“所有人/免登录”） */
  label: string;
  /** 辅助登录态徽标文案 */
  loginTag: string;
  /** 是否受登录门禁保护（用于高亮蓝标） */
  loginProtected: boolean;
  /** 悬停说明文案 */
  tooltip: string;
}

export interface SiteGateBanner {
  title: string;
  desc: string;
  protected: boolean;
}

/**
 * 结合应用整站访问门禁（访问与登录）与单表行级预设（cloud/policies.json），生成不产生歧义的权限展示。
 * 后端执行顺序为：先过 SiteFilter 整站门禁（SSO 登录 / 指定人员），再过表级行权限（CloudPolicy）。
 */
export function describeTablePolicy(
  presetId: string | undefined,
  presets: CloudPreset[],
  accessLevel?: AccessLevel | string | null,
): EffectiveTablePolicy {
  const id = presetId || 'shared';
  const cur = presets.find((p) => p.id === id);
  const rawLabel = cur?.label ?? '所有人可看可改';
  const presetNeedsLogin = cur?.needsLogin ?? false;

  const isMembers = accessLevel === 'members';
  const isLogin = accessLevel === 'login';
  const siteNeedsLogin = isLogin || isMembers;
  const loginProtected = siteNeedsLogin || presetNeedsLogin;

  let label = rawLabel;
  if (isLogin) {
    switch (id) {
      case 'shared':
        label = '已登录员工共享读写';
        break;
      case 'admin_write':
        label = '已登录员工可看，管理员可改';
        break;
      case 'anon_submit':
        label = '已登录员工可提交，管理员查看';
        break;
      case 'function_write':
        label = '已登录员工可看，仅云函数可改';
        break;
      default:
        break;
    }
  } else if (isMembers) {
    switch (id) {
      case 'shared':
        label = '指定成员共享读写';
        break;
      case 'admin_write':
        label = '指定成员可看，管理员可改';
        break;
      case 'anon_submit':
        label = '指定成员可提交，管理员查看';
        break;
      case 'function_write':
        label = '指定成员可看，仅云函数可改';
        break;
      default:
        break;
    }
  }

  let loginTag: string;
  if (isMembers) {
    loginTag = '已受指定人员 SSO 保护';
  } else if (isLogin) {
    loginTag = presetNeedsLogin ? 'SSO 登录后按角色隔离' : '已受 SSO 登录保护';
  } else if (presetNeedsLogin) {
    loginTag = '需要员工登录';
  } else if (id === 'anon_submit') {
    loginTag = '免登录可提交';
  } else if (id === 'function_write') {
    loginTag = '免登录可读';
  } else {
    loginTag = '免登录可访问';
  }

  const gateDesc = isMembers
    ? '应用已启用「指定人员」SSO 门禁，仅名单内已登录员工可进入；'
    : isLogin
      ? '应用已启用「员工登录」SSO 门禁，未登录用户无法访问页面或接口；'
      : '应用当前为「内网公开」；';
  const tooltip = `${gateDesc}本表行级规则为「${label}」（平台接口层强制执行，如需按提交人或管理员隔离请在左侧对话告知 Pallas）。`;

  return { label, loginTag, loginProtected, tooltip };
}

export function describeSiteGate(accessLevel?: AccessLevel | string | null): SiteGateBanner {
  if (accessLevel === 'members') {
    return {
      title: '当前应用门禁：指定人员（SSO 登录）',
      desc: '未登录或不在名单内的员工无法打开页面，也无法调用任何数据库接口；下方表规则仅决定名单内已登录成员之间是否共享或按提交人隔离数据。',
      protected: true,
    };
  }
  if (accessLevel === 'login') {
    return {
      title: '当前应用门禁：员工登录（SSO 登录）',
      desc: '未走公司 SSO 登录的人员无法打开页面，也无法调用任何数据库接口；下方表规则仅决定已登录进来的员工之间是共享读写，还是按本人/管理员隔离。',
      protected: true,
    };
  }
  return {
    title: '当前应用门禁：内网公开（免登录）',
    desc: '公司内网打开链接即可使用，无需登录；如需限制仅已登录员工或指定人员访问，可在左侧「访问与登录」中切换为 SSO 登录。',
    protected: false,
  };
}
