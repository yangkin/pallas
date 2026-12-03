import { Component, lazy, type ComponentType, type ReactNode } from 'react';
import { Icon } from '../lib/icons';

/** 按需加载的模块下载失败（网络抖动、发版后旧文件失效）时，React.lazy 会缓存失败结果；这里在重试时换一个新的 lazy 重新下载 */
// eslint-disable-next-line @typescript-eslint/no-explicit-any
export function retryableLazy<T extends ComponentType<any>>(load: () => Promise<{ default: T }>) {
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  let Lazy: ComponentType<any> = lazy(load);
  const Wrapper = ((props: object) => <Lazy {...props} />) as unknown as T & { reload: () => void };
  Wrapper.reload = () => {
    Lazy = lazy(load);
  };
  return Wrapper;
}

const isChunkError = (e: Error) => /dynamically imported module|Importing a module script failed|Loading chunk|error loading dynamically/i.test(e.message);

const CHUNK_RELOAD_KEY = 'zhiye.chunk-reload-at';

/**
 * 发版后旧的分包文件名被新版本替换，旧页面里的动态导入会 404。
 * 自动刷新一次拿新版本；10 秒内只刷一次，避免循环刷新。
 * @returns 是否触发了刷新（false 表示刚刷过，暂时不刷）
 */
export function reloadForNewVersion(): boolean {
  try {
    const last = Number(sessionStorage.getItem(CHUNK_RELOAD_KEY) || 0);
    if (Date.now() - last < 10_000) return false;
    sessionStorage.setItem(CHUNK_RELOAD_KEY, String(Date.now()));
  } catch {
    // 隐私模式下拿不到 sessionStorage：不自动刷新，避免无限循环，让用户手动点
    return false;
  }
  window.location.reload();
  return true;
}

interface Props {
  children: ReactNode;
  /** 出错区域的名字，用在提示里，比如「代码面板」 */
  area: string;
  /** 重试前的清理，比如换一个新的 lazy */
  onReset?: () => void;
  /** 整页级别：多一个「回到创造」 */
  page?: boolean;
}

/** 某一块出错时只替换这一块，导航、对话等其他区域照常可用 */
export class ErrorBoundary extends Component<Props, { error: Error | null }> {
  state = { error: null as Error | null };

  static getDerivedStateFromError(error: Error) {
    return { error };
  }

  componentDidCatch(error: Error) {
    console.error(`[${this.props.area}]`, error);
    // 发版后旧分包已不存在：直接自动刷新拿新版本，不把错误页甩给用户
    if (isChunkError(error)) reloadForNewVersion();
  }

  reset = () => {
    if (this.state.error && isChunkError(this.state.error)) {
      if (reloadForNewVersion()) return;
    }
    this.props.onReset?.();
    this.setState({ error: null });
  };

  render() {
    const { error } = this.state;
    if (!error) return this.props.children;
    const chunk = isChunkError(error);
    if (this.props.page) {
      return (
        <div className="page-guide-stage is-error" role="alert">
          <div className="page-guide-card">
            <div className="page-guide-emblem" aria-hidden="true">
              <span className="page-guide-halo" />
              <span className="page-guide-icon">
                <Icon name="alert" />
              </span>
            </div>
            <span className="page-guide-badge">{chunk ? '版本已更新' : '页面异常'}</span>
            <h2>{this.props.area}没能打开</h2>
            <p className="page-guide-desc">
              {chunk
                ? '加载页面资源时网络中断或 Pallas 刚刚发布了新版本，刷新即可恢复，你的草稿和记录不会丢失。'
                : '当前界面遇到了一点异常，其他区域与已保存数据不受影响。'}
            </p>
            <div className="page-guide-actions">
              <button type="button" className="page-guide-btn page-guide-primary" onClick={this.reset}>
                <Icon name="refresh" />
                重新尝试
              </button>
              <button type="button" className="page-guide-btn page-guide-secondary" onClick={() => window.location.reload()}>
                刷新页面
              </button>
            </div>
            <div className="page-guide-foot">
              <a className="page-guide-link" href="/apps">
                返回应用列表 →
              </a>
            </div>
          </div>
        </div>
      );
    }
    return (
      <div className="empty-state error-state boundary-error" role="alert">
        <span>
          <Icon name="alert" />
        </span>
        <h3>{this.props.area}没能打开</h3>
        <p>{chunk ? '加载页面文件时网络中断了，或者 Pallas 刚更新过。其他区域不受影响，你的草稿也还在。' : '这一块出了点问题，其他区域不受影响。'}</p>
        <div className="boundary-actions">
          <button type="button" className="subtle-button" onClick={this.reset}>
            <Icon name="refresh" />
            重试
          </button>
          <button type="button" className="text-button" onClick={() => window.location.reload()}>
            刷新整个页面
          </button>
        </div>
      </div>
    );
  }
}
