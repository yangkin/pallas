import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, errorMessage, type HandoverVerifyCheckItem, type HandoverVerifyResult } from '../api/client';
import { Modal } from '../components/Modal';
import { fmtTime } from '../lib/format';
import { Icon } from '../lib/icons';
import { toast } from '../lib/store';

const CHECK_ORDER: Array<{ key: string; label: string; icon: 'users' | 'globe' | 'database' | 'share' | 'cloud' | 'history' }> = [
  { key: 'ownership', label: '归属与编辑权限', icon: 'users' },
  { key: 'liveSite', label: '线上站点与访问快照', icon: 'globe' },
  { key: 'cloudData', label: '云数据库读写', icon: 'database' },
  { key: 'dataSources', label: '外部数据源绑定', icon: 'share' },
  { key: 'feishuConnectors', label: '飞书连接器与授权', icon: 'cloud' },
  { key: 'scheduledTasks', label: '定时任务与触发器', icon: 'history' },
];

const PREVIEW_CATEGORY_KEYS: Array<{
  key: 'code' | 'liveSite' | 'cloudData' | 'dataSources' | 'feishuConnectors' | 'scheduledTasks';
  label: string;
}> = [
  { key: 'code', label: '代码与版本' },
  { key: 'liveSite', label: '线上站点' },
  { key: 'cloudData', label: '云数据库' },
  { key: 'dataSources', label: '数据源' },
  { key: 'feishuConnectors', label: '飞书连接器' },
  { key: 'scheduledTasks', label: '定时/触发器' },
];

function statusBadgeStyle(status?: string): { label: string; bg: string; fg: string; border: string } {
  switch (status) {
    case 'ok':
    case 'ready':
    case 'will_transfer':
      return { label: '正常', bg: '#ecfdf5', fg: '#065f46', border: '#a7f3d0' };
    case 'needs_reauth':
    case 'warning':
    case 'partial':
      return { label: '待重新授权', bg: '#fffbeb', fg: '#92400e', border: '#fcd34d' };
    case 'error':
    case 'failed':
      return { label: '异常', bg: '#fef2f2', fg: '#991b1b', border: '#fca5a5' };
    case 'not_published':
      return { label: '未发布', bg: '#f1f5f9', fg: '#475569', border: '#cbd5e1' };
    case 'not_enabled':
      return { label: '未启用', bg: '#f1f5f9', fg: '#475569', border: '#cbd5e1' };
    case 'disabled':
      return { label: '已停用', bg: '#f1f5f9', fg: '#64748b', border: '#cbd5e1' };
    case 'none':
      return { label: '无配置', bg: '#f8fafc', fg: '#64748b', border: '#e2e8f0' };
    default:
      return { label: status || '已检查', bg: '#f1f5f9', fg: '#334155', border: '#cbd5e1' };
  }
}

function scopeBadgeStyle(scope?: string, label?: string): { text: string; bg: string; fg: string; border: string } {
  switch (scope) {
    case 'live_read_write_probe':
      return { text: label || '已执行实时读写探针（已回滚）', bg: '#ecfdf5', fg: '#047857', border: '#6ee7b7' };
    case 'live_read_probe':
      return { text: label || '已执行实时只读查表', bg: '#f0f9ff', fg: '#0369a1', border: '#7dd3fc' };
    case 'db_record':
      return { text: label || '归属记录核验', bg: '#eef2ff', fg: '#3730a3', border: '#c7d2fe' };
    case 'config_only':
    default:
      return { text: label || '仅配置检查', bg: '#fffbeb', fg: '#92400e', border: '#fde68a' };
  }
}

export function HandoverVerifyModal({
  appId,
  appName,
  onClose,
}: {
  appId: string;
  appName: string;
  onClose: () => void;
}) {
  const navigate = useNavigate();
  const qc = useQueryClient();
  const [running, setRunning] = useState<'readonly' | 'write' | null>(null);
  const [result, setResult] = useState<HandoverVerifyResult | null>(null);
  const [error, setError] = useState('');

  const previewQ = useQuery({
    queryKey: ['handover-preview', appId],
    queryFn: () => api.appHandoverPreview(appId),
  });
  const pv = previewQ.data;

  const runVerify = async (testWrite: boolean) => {
    if (running) return;
    setRunning(testWrite ? 'write' : 'readonly');
    setError('');
    try {
      const res = await api.verifyAppHandover(appId, { testWrite });
      setResult(res);
      void qc.invalidateQueries({ queryKey: ['handover-preview', appId] });
      toast(
        res.readyForProduction
          ? testWrite
            ? '交接体检与写入探针全部通过（探针记录已原子回滚）。'
            : '只读交接体检通过；标记为「仅配置检查」的项目请按指引人工抽检。'
          : '体检完成，发现待处理项，请按下方修复指引逐项处理。',
        res.readyForProduction ? 'ok' : 'error',
      );
    } catch (err) {
      const msg = errorMessage(err);
      setError(msg);
      toast(msg, 'error');
    } finally {
      setRunning(null);
    }
  };

  const activeRecoveryActions = result ? result.recoveryActions : (pv?.recoveryActions ?? []);

  return (
    <Modal
      title={`应用交接体检 · ${appName}`}
      wide
      onClose={() => !running && onClose()}
      footer={
        <>
          <button type="button" className="subtle-button" disabled={!!running} onClick={onClose}>
            关闭
          </button>
          <button
            type="button"
            className="subtle-button"
            disabled={!!running}
            onClick={() => void runVerify(false)}
          >
            <Icon name="refresh" className={running === 'readonly' ? 'spinning' : ''} />
            {running === 'readonly' ? '正在执行只读体检…' : '运行交接体检（只读）'}
          </button>
          <button
            type="button"
            className="primary-button"
            disabled={!!running}
            onClick={() => void runVerify(true)}
          >
            <Icon name="check" />
            {running === 'write' ? '正在执行写入探针…' : '运行体检 + 写入探针（自动回滚）'}
          </button>
        </>
      }
    >
      <div style={{ display: 'flex', flexDirection: 'column', gap: 14, fontSize: 12.5 }}>
        {/* 1. 交接前就绪度概览 */}
        <section
          aria-label="交接前就绪度摘要"
          style={{
            border: '1px solid #e2e8f0',
            borderRadius: 10,
            padding: 12,
            background: '#f8fafc',
            display: 'flex',
            flexDirection: 'column',
            gap: 10,
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
            <b style={{ fontSize: 13, color: '#0f172a' }}>交接前 6 大类就绪度概览</b>
            <button
              type="button"
              className="text-button"
              style={{ fontSize: 12 }}
              disabled={previewQ.isFetching}
              onClick={() => void previewQ.refetch()}
            >
              <Icon name="refresh" className={previewQ.isFetching ? 'spinning' : ''} /> 刷新概览
            </button>
          </div>
          {previewQ.isLoading ? (
            <p className="muted-note" style={{ margin: 0 }}>正在读取交接就绪度清单…</p>
          ) : previewQ.error ? (
            <p className="inline-error" role="alert" style={{ margin: 0 }}>{errorMessage(previewQ.error)}</p>
          ) : pv ? (
            <>
              <div
                style={{
                  display: 'grid',
                  gridTemplateColumns: 'repeat(4, minmax(0, 1fr))',
                  gap: 8,
                }}
              >
                <div style={{ background: '#fff', border: '1px solid #e2e8f0', borderRadius: 8, padding: '8px 10px' }}>
                  <div style={{ fontSize: 11, color: '#64748b' }}>当前线上版本</div>
                  <div style={{ fontWeight: 600, color: '#0f172a', marginTop: 2 }}>
                    {pv.publishedVersion ? `V${pv.publishedVersion.number}` : '未发布'}
                  </div>
                </div>
                <div style={{ background: '#fff', border: '1px solid #e2e8f0', borderRadius: 8, padding: '8px 10px' }}>
                  <div style={{ fontSize: 11, color: '#64748b' }}>当前草稿版本</div>
                  <div style={{ fontWeight: 600, color: '#0f172a', marginTop: 2 }}>
                    {pv.currentVersion ? `V${pv.currentVersion.number}` : '无'}
                    {pv.hasUnpublishedDraft ? (
                      <span style={{ marginLeft: 6, fontSize: 10.5, color: '#b45309', fontWeight: 500 }}>有未发布改动</span>
                    ) : null}
                  </div>
                </div>
                <div style={{ background: '#fff', border: '1px solid #e2e8f0', borderRadius: 8, padding: '8px 10px' }}>
                  <div style={{ fontSize: 11, color: '#64748b' }}>主备联系人</div>
                  <div style={{ fontWeight: 600, color: '#0f172a', marginTop: 2, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }} title={pv.backupContacts.join('、') || pv.owner?.label || '未登记'}>
                    {pv.backupContacts.length ? pv.backupContacts.join('、') : (pv.owner?.label || '未登记')}
                  </div>
                </div>
                <div style={{ background: '#fff', border: '1px solid #e2e8f0', borderRadius: 8, padding: '8px 10px' }}>
                  <div style={{ fontSize: 11, color: '#64748b' }}>待重新授权项</div>
                  <div style={{ fontWeight: 700, color: pv.recoveryActions.length > 0 ? '#b45309' : '#047857', marginTop: 2 }}>
                    {pv.recoveryActions.length} 项
                  </div>
                </div>
              </div>
              <div style={{ display: 'grid', gridTemplateColumns: 'repeat(3, minmax(0, 1fr))', gap: 6 }}>
                {PREVIEW_CATEGORY_KEYS.map(({ key, label }) => {
                  const cat = pv.categories?.[key];
                  const st = statusBadgeStyle(cat?.status);
                  return (
                    <div
                      key={key}
                      style={{
                        background: '#fff',
                        border: '1px solid #e2e8f0',
                        borderRadius: 7,
                        padding: '6px 9px',
                        display: 'flex',
                        flexDirection: 'column',
                        gap: 2,
                      }}
                    >
                      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 4 }}>
                        <span style={{ fontWeight: 600, color: '#334155', fontSize: 11.5 }}>{cat?.label || label}</span>
                        <span
                          style={{
                            fontSize: 10.5,
                            padding: '1px 6px',
                            borderRadius: 999,
                            background: st.bg,
                            color: st.fg,
                            border: `1px solid ${st.border}`,
                            whiteSpace: 'nowrap',
                          }}
                        >
                          {st.label}
                        </span>
                      </div>
                      <span style={{ fontSize: 11, color: '#64748b', lineHeight: 1.4 }}>{cat?.summary || '—'}</span>
                    </div>
                  );
                })}
              </div>
            </>
          ) : null}
        </section>

        <div
          style={{
            padding: '8px 11px',
            borderRadius: 8,
            background: '#f0f9ff',
            border: '1px solid #bae6fd',
            color: '#0c4a6e',
            fontSize: 11.5,
            lineHeight: 1.5,
          }}
        >
          <b>体检边界说明：</b>「云数据库」会执行真实查表（选择写入探针时会在独立事务中插入测试记录并原子回滚，不污染业务数据）；
          「线上站点」「外部数据源」「飞书连接器」「定时任务」当前为<b>仅配置检查</b>（不主动调用外部 HTTP 或向飞书群发消息），请结合下方手动核验步骤确认端到端可用。
        </div>

        {error ? (
          <p className="inline-error" role="alert" style={{ margin: 0 }}>
            {error}
          </p>
        ) : null}

        {/* 2. 实时体检结果 */}
        {result ? (
          <section aria-label="交接体检结果" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
            <div
              role="status"
              style={{
                padding: '10px 12px',
                borderRadius: 9,
                border: `1.5px solid ${result.readyForProduction ? '#10b981' : result.needsReauth ? '#f59e0b' : '#ef4444'}`,
                background: result.readyForProduction ? '#ecfdf5' : result.needsReauth ? '#fffbeb' : '#fef2f2',
                color: result.readyForProduction ? '#065f46' : result.needsReauth ? '#92400e' : '#991b1b',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 8,
                flexWrap: 'wrap',
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', gap: 7 }}>
                <Icon name={result.readyForProduction ? 'check' : 'alert'} />
                <b>
                  {result.readyForProduction
                    ? '体检通过 · 当前配置与云表就绪'
                    : result.needsReauth
                      ? `存在 ${result.recoveryActions.length} 项待重新授权 / 绑定`
                      : '云数据库读写体检存在异常'}
                </b>
              </div>
              <span style={{ fontSize: 11, opacity: 0.85 }}>
                执行人 {result.actor} · {fmtTime(result.verifiedAt)}
              </span>
            </div>

            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              {CHECK_ORDER.map(({ key, label, icon }) => {
                const ck: HandoverVerifyCheckItem | undefined = result.checks?.[key];
                if (!ck) return null;
                const st = statusBadgeStyle(ck.status);
                const sc = scopeBadgeStyle(ck.verificationScope, ck.verificationScopeLabel);
                const wp = ck.writeProbe;
                return (
                  <article
                    key={key}
                    style={{
                      border: '1px solid #e2e8f0',
                      borderRadius: 9,
                      padding: '10px 12px',
                      background: '#fff',
                      display: 'flex',
                      flexDirection: 'column',
                      gap: 5,
                    }}
                  >
                    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                      <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                        <Icon name={icon} />
                        <b style={{ color: '#0f172a', fontSize: 12.5 }}>{label}</b>
                        <span
                          style={{
                            fontSize: 10.5,
                            padding: '1px 7px',
                            borderRadius: 999,
                            background: st.bg,
                            color: st.fg,
                            border: `1px solid ${st.border}`,
                            fontWeight: 600,
                          }}
                        >
                          {st.label}
                        </span>
                      </div>
                      <span
                        title={`核验深度：${ck.verificationScope || 'config_only'}`}
                        style={{
                          fontSize: 10.5,
                          padding: '1px 8px',
                          borderRadius: 6,
                          background: sc.bg,
                          color: sc.fg,
                          border: `1px solid ${sc.border}`,
                          fontWeight: 500,
                        }}
                      >
                        {sc.text}
                      </span>
                    </div>
                    <div style={{ color: '#334155', lineHeight: 1.5 }}>{ck.summary || '—'}</div>
                    {wp ? (
                      <div
                        style={{
                          fontSize: 11.5,
                          color: wp.ok ? '#047857' : '#b91c1c',
                          background: wp.ok ? '#f0fdf4' : '#fef2f2',
                          border: `1px solid ${wp.ok ? '#bbf7d0' : '#fecaca'}`,
                          borderRadius: 6,
                          padding: '4px 8px',
                        }}
                      >
                        写入探针：{wp.ok ? (wp.detail || '已通过并回滚') : (wp.error || '写入探针失败')}
                      </div>
                    ) : null}
                    {ck.nextManualStep ? (
                      <div style={{ fontSize: 11.5, color: '#64748b', lineHeight: 1.45 }}>
                        <b style={{ color: '#475569' }}>建议人工核验：</b>
                        {ck.nextManualStep}
                      </div>
                    ) : null}
                  </article>
                );
              })}
            </div>
          </section>
        ) : (
          <div
            style={{
              textAlign: 'center',
              padding: '18px 12px',
              border: '1px dashed #cbd5e1',
              borderRadius: 10,
              color: '#64748b',
              fontSize: 12,
            }}
          >
            点击右下角 <b>「运行交接体检（只读）」</b> 或 <b>「运行体检 + 写入探针（自动回滚）」</b>，实时生成 6 大类接手核验报告。
          </div>
        )}

        {/* 3. 待处理恢复动作 */}
        {activeRecoveryActions.length > 0 ? (
          <section
            aria-label="待处理恢复动作"
            style={{
              border: '1px solid #fcd34d',
              background: '#fffbeb',
              borderRadius: 10,
              padding: 12,
              display: 'flex',
              flexDirection: 'column',
              gap: 8,
            }}
          >
            <b style={{ color: '#92400e', fontSize: 12.5 }}>
              待处理修复项（{activeRecoveryActions.length} 项）
            </b>
            {activeRecoveryActions.map((act, idx) => (
              <div
                key={idx}
                style={{
                  background: '#fff',
                  border: '1px solid #fde68a',
                  borderRadius: 8,
                  padding: '8px 10px',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 10,
                }}
              >
                <div style={{ display: 'flex', flexDirection: 'column', gap: 2, minWidth: 0 }}>
                  <b style={{ color: '#78350f', fontSize: 12 }}>{act.label}</b>
                  <span style={{ color: '#92400e', fontSize: 11.5 }}>{act.reason}</span>
                  {act.affectedFeatures?.length ? (
                    <span style={{ color: '#64748b', fontSize: 11 }}>
                      影响功能：{act.affectedFeatures.join('、')}
                    </span>
                  ) : null}
                </div>
                {act.recoveryPath ? (
                  <button
                    type="button"
                    className="subtle-button"
                    style={{ whiteSpace: 'nowrap', fontSize: 11.5, padding: '4px 10px' }}
                    onClick={() => {
                      onClose();
                      navigate(act.recoveryPath);
                    }}
                  >
                    前往修复 <Icon name="arrow" />
                  </button>
                ) : null}
              </div>
            ))}
          </section>
        ) : null}
      </div>
    </Modal>
  );
}
