CREATE TABLE app_storage (
    app_id TEXT PRIMARY KEY REFERENCES app(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'on' CHECK (status IN ('on', 'off')),
    storage_prefix TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_app_storage_status ON app_storage(status);
