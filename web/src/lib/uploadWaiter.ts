/**
 * 同步感知上传队列状态并支持发送前自动等待所有在途上传完成。
 * 彻底消除「刚选完图片/ZIP 就按回车 → 文字先发出去、附件晚一步落回输入框」的竞态问题。
 */
export interface UploadBatchOutcome<T> {
  uploaded: T[];
  failed: number;
}

export interface WaitUploadsResult<T> {
  ok: boolean;
  uploaded: T[];
  failed: number;
}

export interface UploadWaiter<T> {
  track: (batch: Promise<UploadBatchOutcome<T>>) => Promise<UploadBatchOutcome<T>>;
  isUploading: () => boolean;
  waitAll: () => Promise<WaitUploadsResult<T>>;
}

export function createUploadWaiter<T>(): UploadWaiter<T> {
  const active = new Set<Promise<UploadBatchOutcome<T>>>();
  const liveWaiters = new Set<Set<Promise<UploadBatchOutcome<T>>>>();

  const track = (batch: Promise<UploadBatchOutcome<T>>): Promise<UploadBatchOutcome<T>> => {
    const safe = batch.catch((): UploadBatchOutcome<T> => ({ uploaded: [], failed: 1 }));
    active.add(safe);
    for (const bucket of liveWaiters) bucket.add(safe);
    void safe.finally(() => {
      active.delete(safe);
    });
    return safe;
  };

  const isUploading = () => active.size > 0;

  const waitAll = async (): Promise<WaitUploadsResult<T>> => {
    const uploaded: T[] = [];
    let failed = 0;
    const seen = new Set<Promise<UploadBatchOutcome<T>>>();
    const bucket = new Set<Promise<UploadBatchOutcome<T>>>(active);
    liveWaiters.add(bucket);
    try {
      while (true) {
        const round = Array.from(bucket).filter((p) => !seen.has(p));
        if (round.length === 0) break;
        round.forEach((p) => seen.add(p));
        const outcomes = await Promise.all(round);
        for (const o of outcomes) {
          if (o.uploaded.length) uploaded.push(...o.uploaded);
          failed += o.failed;
        }
      }
    } finally {
      liveWaiters.delete(bucket);
    }
    return { ok: failed === 0, uploaded, failed };
  };

  return { track, isUploading, waitAll };
}

/** 合并已存附件与刚完成上传的附件，按 id 去重保序。 */
export function mergeUniqueAssets<T extends { id: string }>(current: T[], newlyUploaded: T[]): T[] {
  if (!newlyUploaded.length) return [...current];
  const out = [...current];
  const ids = new Set(out.map((a) => a.id));
  for (const item of newlyUploaded) {
    if (!ids.has(item.id)) {
      ids.add(item.id);
      out.push(item);
    }
  }
  return out;
}

/** 发送完成后仅移除本次真正发出的附件 id，绝不误删用户在流式回复期间新拖入的下一轮附件。 */
export function removeSentAssets<T extends { id: string }>(current: T[], sent: T[]): T[] {
  if (!sent.length) return current;
  const sentIds = new Set(sent.map((a) => a.id));
  return current.filter((a) => !sentIds.has(a.id));
}
