import { useEffect, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react';
import { createPortal } from 'react-dom';
import { api, errorMessage } from '../api/client';
import type { Asset } from '../api/types';
import { Icon } from '../lib/icons';
import { MAX_ATTACHMENTS } from '../lib/clipboardPaste';
import { toast, useUi } from '../lib/store';

interface AddMenuButtonProps {
  /** create：创造页（含导入代码）；workbench：修改已有应用（无导入代码） */
  variant?: 'create' | 'workbench';

  /** ＋ 按钮的 class（创造页 / 工作台样式不同） */
  buttonClassName?: string;
  /** 不提供时（工作台对话）上传文件不可用 */
  onAttach?: (asset: Asset) => void;
  /** 可选：统一走输入框的上传队列，立即可见缩略图与上传中状态 */
  onUploadFiles?: (files: Iterable<File>) => Promise<unknown>;
  attachedCount?: number;
  maxAttachments?: number;
  /** 弹层向上展开（输入框靠近页面底部时） */
  placement?: 'bottom' | 'top';
}

const MAX_ASSET_MB = 20;

/** 上传一批文件为参考素材（选择文件、粘贴文件共用）。返回成功上传的份数。 */
export async function attachFiles(
  files: Iterable<File>,
  onAttach: (asset: Asset) => void,
  attachedCount: number,
  maxAttachments = MAX_ATTACHMENTS,
): Promise<number> {
  const room = Math.max(0, maxAttachments - attachedCount);
  const list = Array.from(files).slice(0, room);
  if (!list.length) {
    toast(`最多添加 ${maxAttachments} 份参考素材。`, 'error');
    return 0;
  }
  let ok = 0;
  let normalOk = 0;
  for (const file of list) {
    if (file.size > MAX_ASSET_MB * 1048576) {
      toast(`${file.name} 超过 ${MAX_ASSET_MB} MB，请压缩后再上传。`, 'error');
      continue;
    }
    try {
      const asset = await api.uploadAsset(file);
      onAttach(asset);
      ok++;
      if (asset.encrypted) {
        toast(asset.encryptedHint || `${file.name} 被公司文档加密系统加密，AI 读不到里面的内容，请先解密后再上传。`, 'error');
      } else {
        normalOk++;
      }
    } catch (error) {
      toast(`${file.name}：${errorMessage(error)}`, 'error');
    }
  }
  if (normalOk) toast(`已上传 ${normalOk} 份参考素材。`);
  return ok;
}

/** 输入框 onPaste：兼容旧调用；推荐使用 useComposerAssets 获得完整 Word 富文本与图文混合粘贴体验。 */
export function handleAssetPaste(
  e: { clipboardData: DataTransfer | null; preventDefault: () => void },
  onAttach: (asset: Asset) => void,
  attachedCount: number,
  maxAttachments = MAX_ATTACHMENTS,
) {
  const files = e.clipboardData?.files;
  if (!files || files.length === 0) return;
  e.preventDefault();
  void attachFiles(files, onAttach, attachedCount, maxAttachments);
}

/** 「添加素材」＋ 按钮与下拉菜单（meoo 式 popover，无遮罩）。 */
export function AddMenuButton({
  variant = 'create',
  buttonClassName = 'icon-button add-button',
  onAttach,
  onUploadFiles,
  attachedCount = 0,
  maxAttachments = MAX_ATTACHMENTS,
  placement = 'bottom',
}: AddMenuButtonProps) {
  const [open, setOpen] = useState(false);
  // 弹层用 fixed 定位，避免被对话面板等 overflow:hidden 的容器裁掉
  const [pos, setPos] = useState<{ left: number; top?: number; bottom?: number }>({ left: 0 });
  const place = () => {
    const r = btn.current?.getBoundingClientRect();
    if (!r) return;
    const left = Math.max(8, Math.min(r.left, window.innerWidth - 236));
    setPos(placement === 'top' ? { left, bottom: window.innerHeight - r.top + 8 } : { left, top: r.bottom + 8 });
  };
  const [uploading, setUploading] = useState(false);
  const wrap = useRef<HTMLDivElement>(null);
  const btn = useRef<HTMLButtonElement>(null);
  const menu = useRef<HTMLDivElement>(null);
  const picker = useRef<HTMLInputElement>(null);
  const setImportOpen = useUi((s) => s.setImportOpen);

  const close = (focusButton = false) => {
    setOpen(false);
    if (focusButton) btn.current?.focus();
  };

  useEffect(() => {
    if (!open) return;
    const onDown = (e: PointerEvent) => {
      const t = e.target instanceof Node ? e.target : null;
      if (!t || (!wrap.current?.contains(t) && !menu.current?.contains(t))) close();
    };
    const onScroll = (e: Event) => {
      const t = e.target instanceof Node ? e.target : null;
      if (!t || !menu.current?.contains(t)) close();
    };
    const onBlur = () => close();
    window.addEventListener('scroll', onScroll, true);
    window.addEventListener('resize', onScroll);
    window.addEventListener('blur', onBlur);
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.stopPropagation();
        close(true);
      }
    };
    document.addEventListener('pointerdown', onDown, true);
    document.addEventListener('keydown', onKey, true);
    requestAnimationFrame(() => menu.current?.querySelector<HTMLElement>('[role="menuitem"]:not([aria-disabled="true"])')?.focus());
    return () => {
      document.removeEventListener('pointerdown', onDown, true);
      document.removeEventListener('keydown', onKey, true);
      window.removeEventListener('scroll', onScroll, true);
      window.removeEventListener('resize', onScroll);
      window.removeEventListener('blur', onBlur);
    };
  }, [open]);

  const canUpload = Boolean(onUploadFiles || onAttach);
  const upload = async (files: FileList | null) => {
    if (!files || !canUpload) return;
    setUploading(true);
    try {
      if (onUploadFiles) await onUploadFiles(files);
      else if (onAttach) await attachFiles(files, onAttach, attachedCount, maxAttachments);
    } finally {
      setUploading(false);
    }
  };

  const onMenuKey = (e: ReactKeyboardEvent<HTMLDivElement>) => {
    const items = Array.from(menu.current?.querySelectorAll<HTMLElement>(':scope > [role="menuitem"]') ?? []);
    const idx = items.indexOf(document.activeElement as HTMLElement);
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      e.preventDefault();
      const step = e.key === 'ArrowDown' ? 1 : -1;
      items[(idx + step + items.length) % items.length]?.focus();
    } else if (e.key === 'Home') {
      e.preventDefault();
      items[0]?.focus();
    } else if (e.key === 'End') {
      e.preventDefault();
      items[items.length - 1]?.focus();
    }
  };

  return (
    <div className="add-menu-wrap" ref={wrap}>
      <button
        ref={btn}
        type="button"
        className={`${buttonClassName} ${open ? 'active' : ''}`}
        aria-label="添加素材"
        aria-haspopup="menu"
        aria-expanded={open}
        onClick={() => {
          if (open) return close();
          place();
          setOpen(true);
        }}
      >
        <Icon name={uploading ? 'refresh' : 'plus'} className={uploading ? 'spinning' : ''} />
      </button>
      <input
        ref={picker}
        type="file"
        multiple
        hidden
        accept="image/*,application/pdf,application/zip,application/x-zip-compressed,text/*,.md,.txt,.csv,.json,.html,.htm,.css,.js,.ts,.tsx,.vue,.docx,.xlsx,.pptx,.zip"
        onChange={(e) => {
          void upload(e.target.files);
          e.target.value = '';
        }}
      />
      {open
        ? createPortal(
        <div className={`add-menu add-menu-${placement}`} role="menu" aria-label="添加素材" ref={menu} onKeyDown={onMenuKey} style={pos}>
          <button
            type="button"
            role="menuitem"
            aria-label="上传文件或图片"
            aria-disabled={!canUpload || uploading}
            className="add-menu-item"
            title={canUpload ? `图片、PDF、Word/Excel/PPT、ZIP 压缩包与文本，最多 ${maxAttachments} 份、单个 ≤ ${MAX_ASSET_MB} MB；也支持直接粘贴或拖入输入框` : '创建应用时可以添加参考文件'}
            onClick={() => {
              if (!canUpload || uploading) return toast(canUpload ? '正在上传…' : '创建应用时可以添加参考文件。');
              close();
              picker.current?.click();
            }}
          >
            <Icon name="clip" />
            <span>
              上传文件或图片
              <small>{canUpload ? `最多 ${maxAttachments} 份 · 单个 ≤ ${MAX_ASSET_MB} MB` : '创建应用时可添加'}</small>
            </span>
          </button>
          {variant === 'create' ? (
          <button
            type="button"
            role="menuitem"
            aria-label="导入代码并部署"
            className="add-menu-item"
            onClick={() => {
              close();
              setImportOpen(true);
            }}
          >
            <Icon name="code" />
            <span>导入代码并部署</span>
          </button>
          ) : null}
        </div>
,
            document.body,
          )
        : null}
    </div>
  );
}

/** 输入框里显示已添加的数据源 */
export function SourceChips({
  sources,
  onRemove,
  maxVisible = 2,
}: {
  sources: { id: string; name: string }[];
  onRemove: (id: string) => void;
  maxVisible?: number;
}) {
  const [expanded, setExpanded] = useState(false);
  const overflow = sources.length > maxVisible;
  const visible = expanded || !overflow ? sources : sources.slice(0, maxVisible);
  return (
    <>
      {visible.map((s) => (
        <span key={'d' + s.id} className="skill-chip source-chip" title={`数据源 · ${s.name}`}>
          <Icon name="database" />
          <span className="chip-label">数据源 · {s.name}</span>
          <button type="button" aria-label={`移除数据源 ${s.name}`} onClick={() => onRemove(s.id)}>
            <Icon name="close" />
          </button>
        </span>
      ))}
      {overflow ? (
        <button
          type="button"
          className="chip-overflow-toggle"
          title={expanded ? '收起多余数据源' : `查看全部 ${sources.length} 个数据源：${sources.slice(maxVisible).map((s) => s.name).join('、')}`}
          onClick={() => setExpanded((v) => !v)}
        >
          {expanded ? '收起' : `+${sources.length - maxVisible} 个`}
        </button>
      ) : null}
    </>
  );
}
