import type { ReactNode } from 'react';
import { useNavigate } from 'react-router-dom';
import { Icon, type IconName } from '../lib/icons';

export function EmptyState({
  title,
  desc,
  canCreate,
  icon = 'search',
  action,
}: {
  title: string;
  desc: string;
  canCreate?: boolean;
  icon?: IconName;
  action?: ReactNode;
}) {
  const navigate = useNavigate();
  return (
    <div className="empty-state">
      <span>
        <Icon name={icon} />
      </span>
      <h3>{title}</h3>
      <p>{desc}</p>
      {canCreate || action ? (
        <div className="empty-state-actions">
          {canCreate ? (
            <button type="button" className="subtle-button" onClick={() => navigate('/create')}>
              <Icon name="plus" />
              去创造
            </button>
          ) : null}
          {action}
        </div>
      ) : null}
    </div>
  );
}

export function LoadingState({ label = '正在加载…' }: { label?: string }) {
  return (
    <div className="empty-state loading-state" role="status">
      <span className="spinning">
        <Icon name="refresh" />
      </span>
      <p>{label}</p>
    </div>
  );
}

export function ErrorState({ message, onRetry }: { message: string; onRetry?: () => void }) {
  return (
    <div className="empty-state error-state" role="alert">
      <span>
        <Icon name="alert" />
      </span>
      <h3>暂时没能加载</h3>
      <p>{message}</p>
      {onRetry ? (
        <button type="button" className="subtle-button" onClick={onRetry}>
          <Icon name="refresh" />
          重新加载
        </button>
      ) : null}
    </div>
  );
}

export interface GuideAction {
  label: string;
  icon?: IconName;
  onClick: () => void;
}

/**
 * 全页异常 / 404 引导页（如应用已删除、无权限访问或页面加载失败）：
 * 统一居中卡片、清晰主次按钮与可操作去向，避免两个孤立按钮上下悬空。
 */
export function PageGuideState({
  tone = 'notfound',
  badge,
  icon,
  title,
  desc,
  primaryAction,
  secondaryAction,
  footerHint,
  footerAction,
}: {
  tone?: 'notfound' | 'error';
  badge: string;
  icon?: IconName;
  title: string;
  desc: string;
  primaryAction: GuideAction;
  secondaryAction?: GuideAction;
  footerHint?: string;
  footerAction?: { label: string; onClick: () => void };
}) {
  const glyph: IconName = icon ?? (tone === 'error' ? 'alert' : 'grid');
  return (
    <div className={`page-guide-stage is-${tone}`} role={tone === 'error' ? 'alert' : 'status'}>
      <div className="page-guide-card">
        <div className="page-guide-emblem" aria-hidden="true">
          <span className="page-guide-halo" />
          <span className="page-guide-icon">
            <Icon name={glyph} />
          </span>
        </div>
        <span className="page-guide-badge">{badge}</span>
        <h2>{title}</h2>
        <p className="page-guide-desc">{desc}</p>
        <div className="page-guide-actions">
          <button type="button" className="page-guide-btn page-guide-primary" onClick={primaryAction.onClick}>
            {primaryAction.icon ? <Icon name={primaryAction.icon} /> : null}
            {primaryAction.label}
          </button>
          {secondaryAction ? (
            <button type="button" className="page-guide-btn page-guide-secondary" onClick={secondaryAction.onClick}>
              {secondaryAction.icon ? <Icon name={secondaryAction.icon} /> : null}
              {secondaryAction.label}
            </button>
          ) : null}
        </div>
        {footerHint || footerAction ? (
          <div className="page-guide-foot">
            {footerHint ? <span>{footerHint}</span> : null}
            {footerAction ? (
              <button type="button" className="page-guide-link" onClick={footerAction.onClick}>
                {footerAction.label}
              </button>
            ) : null}
          </div>
        ) : null}
      </div>
    </div>
  );
}
