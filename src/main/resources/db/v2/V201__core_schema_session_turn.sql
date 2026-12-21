-- V201: 创建独立 memory_v2 模式、版本登记、主体映射、会话与轮次状态表（空库冷启动，无样例数据）
CREATE SCHEMA IF NOT EXISTS memory_v2;

CREATE TABLE IF NOT EXISTS memory_v2.schema_migration (
    version     VARCHAR(32)  PRIMARY KEY,
    description VARCHAR(256) NOT NULL,
    applied_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS memory_v2.subject_principal (
    tenant_id          VARCHAR(64)  NOT NULL,
    user_id            VARCHAR(64)  NOT NULL,
    display_name       VARCHAR(128) NOT NULL,
    allowed_depts      TEXT         NOT NULL DEFAULT '',
    zone_id            VARCHAR(64)  NOT NULL DEFAULT 'Asia/Shanghai',
    permission_version BIGINT       NOT NULL DEFAULT 1,
    memory_epoch       BIGINT       NOT NULL DEFAULT 1,
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, user_id)
);

CREATE TABLE IF NOT EXISTS memory_v2.session (
    id             UUID         PRIMARY KEY,
    tenant_id      VARCHAR(64)  NOT NULL,
    user_id        VARCHAR(64)  NOT NULL,
    title          VARCHAR(200) NOT NULL DEFAULT '新对话',
    version        INT          NOT NULL DEFAULT 0,
    last_seq       INT          NOT NULL DEFAULT 0,
    covered_seq    INT          NOT NULL DEFAULT 0,
    active_turn_id UUID         NULL,
    working_state  JSONB        NOT NULL DEFAULT '{}'::jsonb,
    archive_state  VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    archive_epoch  INT          NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_v2_session_subject UNIQUE (tenant_id, user_id, id),
    CONSTRAINT ck_v2_session_seq CHECK (covered_seq >= 0 AND covered_seq <= last_seq),
    CONSTRAINT ck_v2_session_archive_state CHECK (archive_state IN ('ACTIVE', 'ARCHIVING', 'READY', 'ERROR'))
);

CREATE INDEX IF NOT EXISTS idx_v2_session_subject_updated
    ON memory_v2.session (tenant_id, user_id, updated_at DESC);

CREATE TABLE IF NOT EXISTS memory_v2.turn (
    id               UUID         PRIMARY KEY,
    session_id       UUID         NOT NULL,
    tenant_id        VARCHAR(64)  NOT NULL,
    user_id          VARCHAR(64)  NOT NULL,
    operation        VARCHAR(32)  NOT NULL DEFAULT 'TURN_SUBMIT',
    request_key      VARCHAR(128) NOT NULL,
    body_hash        VARCHAR(128) NOT NULL,
    expected_version INT          NOT NULL,
    mode             VARCHAR(16)  NOT NULL,
    intent           VARCHAR(16)  NOT NULL,
    state            VARCHAR(16)  NOT NULL,
    attempt          INT          NOT NULL DEFAULT 0,
    lease_until      TIMESTAMPTZ  NULL,
    deadline         TIMESTAMPTZ  NOT NULL,
    input_cipher     TEXT         NOT NULL DEFAULT '',
    result_json      JSONB        NULL,
    error_code       VARCHAR(64)  NULL,
    error_message    VARCHAR(256) NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_v2_turn_session FOREIGN KEY (tenant_id, user_id, session_id)
        REFERENCES memory_v2.session (tenant_id, user_id, id) ON DELETE CASCADE,
    CONSTRAINT uk_v2_turn_idempotency UNIQUE (tenant_id, user_id, operation, request_key),
    CONSTRAINT uk_v2_turn_subject_id UNIQUE (tenant_id, user_id, id),
    CONSTRAINT ck_v2_turn_mode CHECK (mode IN ('NORMAL', 'READ_ONLY')),
    CONSTRAINT ck_v2_turn_intent CHECK (intent IN ('AUTO', 'TICKETS')),
    CONSTRAINT ck_v2_turn_state CHECK (state IN ('QUEUED', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED'))
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_v2_turn_active_per_session
    ON memory_v2.turn (session_id)
    WHERE state IN ('QUEUED', 'RUNNING');

CREATE INDEX IF NOT EXISTS idx_v2_turn_claim
    ON memory_v2.turn (state, lease_until, created_at, id)
    WHERE state IN ('QUEUED', 'RUNNING');
