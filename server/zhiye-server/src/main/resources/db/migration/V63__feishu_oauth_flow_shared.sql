-- 飞书 Device Flow 会话跨 API 副本共享：不保存 App Secret，仅保存设备码和流程元数据
CREATE TABLE IF NOT EXISTS workspace_feishu_oauth_flow (
    flow_id          TEXT PRIMARY KEY,
    workspace_id     TEXT NOT NULL REFERENCES workspace(id) ON DELETE CASCADE,
    brand            TEXT NOT NULL DEFAULT 'feishu',
    app_id           TEXT NOT NULL,
    device_code      TEXT NOT NULL,
    user_code        TEXT,
    verification_url TEXT NOT NULL,
    requested_scope  TEXT NOT NULL DEFAULT '',
    api_base         TEXT NOT NULL,
    accounts_base    TEXT NOT NULL,
    interval_seconds INTEGER NOT NULL DEFAULT 3,
    expires_at       TIMESTAMPTZ NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_workspace_feishu_oauth_flow_ws
    ON workspace_feishu_oauth_flow (workspace_id, expires_at DESC);
CREATE INDEX IF NOT EXISTS idx_workspace_feishu_oauth_flow_expires
    ON workspace_feishu_oauth_flow (expires_at);
