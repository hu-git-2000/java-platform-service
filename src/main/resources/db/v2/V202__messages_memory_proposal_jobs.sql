-- V202: 消息、摘要、长期记忆槽位与版本、提案、来源关联及后台任务表
CREATE TABLE IF NOT EXISTS memory_v2.message (
    id                    UUID        PRIMARY KEY,
    session_id            UUID        NOT NULL,
    tenant_id             VARCHAR(64) NOT NULL,
    user_id               VARCHAR(64) NOT NULL,
    seq                   INT         NOT NULL,
    turn_id               UUID        NOT NULL,
    role                  VARCHAR(16) NOT NULL,
    content_cipher        TEXT        NOT NULL,
    card_ref              UUID        NULL,
    access_scope          VARCHAR(64) NOT NULL DEFAULT 'OWNER',
    mode                  VARCHAR(16) NOT NULL DEFAULT 'NORMAL',
    excluded_from_archive BOOLEAN     NOT NULL DEFAULT FALSE,
    deleted_at            TIMESTAMPTZ NULL,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_v2_msg_session FOREIGN KEY (tenant_id, user_id, session_id)
        REFERENCES memory_v2.session (tenant_id, user_id, id) ON DELETE CASCADE,
    CONSTRAINT uk_v2_msg_session_seq UNIQUE (session_id, seq),
    CONSTRAINT uk_v2_msg_turn_role UNIQUE (turn_id, role),
    CONSTRAINT uk_v2_msg_subject_id UNIQUE (tenant_id, user_id, id),
    CONSTRAINT ck_v2_msg_role CHECK (role IN ('user', 'assistant'))
);

CREATE INDEX IF NOT EXISTS idx_v2_msg_session_seq
    ON memory_v2.message (tenant_id, user_id, session_id, seq);

CREATE TABLE IF NOT EXISTS memory_v2.summary (
    id              UUID        PRIMARY KEY,
    session_id      UUID        NOT NULL,
    tenant_id       VARCHAR(64) NOT NULL,
    user_id         VARCHAR(64) NOT NULL,
    kind            VARCHAR(16) NOT NULL,
    through_seq     INT         NOT NULL,
    archive_epoch   INT         NOT NULL DEFAULT 0,
    source_version  INT         NOT NULL DEFAULT 1,
    body_cipher     TEXT        NOT NULL,
    open_items_json JSONB       NOT NULL DEFAULT '[]'::jsonb,
    status          VARCHAR(16) NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_v2_summary_session FOREIGN KEY (tenant_id, user_id, session_id)
        REFERENCES memory_v2.session (tenant_id, user_id, id) ON DELETE CASCADE,
    CONSTRAINT uk_v2_summary_ver UNIQUE (session_id, kind, archive_epoch, source_version),
    CONSTRAINT ck_v2_summary_kind CHECK (kind IN ('ROLLING', 'ARCHIVE')),
    CONSTRAINT ck_v2_summary_status CHECK (status IN ('ACTIVE', 'SUPERSEDED', 'INVALIDATED'))
);

CREATE TABLE IF NOT EXISTS memory_v2.memory_item (
    id             UUID         PRIMARY KEY,
    tenant_id      VARCHAR(64)  NOT NULL,
    user_id        VARCHAR(64)  NOT NULL,
    type           VARCHAR(16)  NOT NULL,
    scope_kind     VARCHAR(16)  NOT NULL,
    scope_id       VARCHAR(128) NOT NULL,
    normalized_key VARCHAR(128) NOT NULL,
    display_key    VARCHAR(128) NOT NULL,
    active_version INT          NOT NULL DEFAULT 0,
    state          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    expires_at     TIMESTAMPTZ  NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_v2_memory_item_slot UNIQUE (tenant_id, user_id, type, scope_kind, scope_id, normalized_key),
    CONSTRAINT uk_v2_memory_item_subject UNIQUE (tenant_id, user_id, id),
    CONSTRAINT ck_v2_memory_type CHECK (type IN ('PREFERENCE', 'ALIAS', 'EXPERIENCE')),
    CONSTRAINT ck_v2_memory_scope_kind CHECK (scope_kind IN ('GLOBAL', 'FLOW')),
    CONSTRAINT ck_v2_memory_state CHECK (state IN ('ACTIVE', 'REVOKED', 'DELETED', 'SUSPENDED'))
);

CREATE INDEX IF NOT EXISTS idx_v2_memory_active_lookup
    ON memory_v2.memory_item (tenant_id, user_id, state, type, scope_kind, scope_id);

CREATE TABLE IF NOT EXISTS memory_v2.memory_version (
    id                UUID         PRIMARY KEY,
    item_id           UUID         NOT NULL,
    tenant_id         VARCHAR(64)  NOT NULL,
    user_id           VARCHAR(64)  NOT NULL,
    version           INT          NOT NULL,
    typed_value       TEXT         NOT NULL,
    target_flow_id    VARCHAR(128) NULL,
    target_stage_id   VARCHAR(128) NULL,
    source_message_id UUID         NULL,
    origin            VARCHAR(32)  NOT NULL,
    changed_by        VARCHAR(64)  NOT NULL,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_v2_memver_item FOREIGN KEY (tenant_id, user_id, item_id)
        REFERENCES memory_v2.memory_item (tenant_id, user_id, id) ON DELETE CASCADE,
    CONSTRAINT uk_v2_memver_version UNIQUE (item_id, version)
);

CREATE TABLE IF NOT EXISTS memory_v2.proposal (
    id                      UUID         PRIMARY KEY,
    turn_id                 UUID         NOT NULL,
    tenant_id               VARCHAR(64)  NOT NULL,
    user_id                 VARCHAR(64)  NOT NULL,
    operation               VARCHAR(16)  NOT NULL,
    memory_type             VARCHAR(16)  NOT NULL,
    key                     VARCHAR(128) NOT NULL,
    normalized_key          VARCHAR(128) NOT NULL,
    scope                   VARCHAR(128) NOT NULL,
    scope_kind              VARCHAR(16)  NOT NULL,
    scope_id                VARCHAR(128) NOT NULL,
    old_value               TEXT         NULL,
    new_value               TEXT         NULL,
    target_flow_id          VARCHAR(128) NULL,
    target_stage_id         VARCHAR(128) NULL,
    source_excerpt          TEXT         NOT NULL,
    source_message_id       UUID         NULL,
    expected_memory_version INT          NOT NULL,
    expires_at              TIMESTAMPTZ  NOT NULL,
    state                   VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    decided_at              TIMESTAMPTZ  NULL,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_v2_proposal_turn UNIQUE (turn_id),
    CONSTRAINT fk_v2_proposal_turn FOREIGN KEY (tenant_id, user_id, turn_id)
        REFERENCES memory_v2.turn (tenant_id, user_id, id) ON DELETE CASCADE,
    CONSTRAINT ck_v2_proposal_op CHECK (operation IN ('CREATE', 'REPLACE', 'REVOKE')),
    CONSTRAINT ck_v2_proposal_type CHECK (memory_type IN ('ALIAS', 'PREFERENCE', 'EXPERIENCE')),
    CONSTRAINT ck_v2_proposal_state CHECK (state IN ('PENDING', 'CONFIRMED', 'REJECTED', 'EXPIRED', 'SUPERSEDED'))
);

CREATE INDEX IF NOT EXISTS idx_v2_proposal_subject_state
    ON memory_v2.proposal (tenant_id, user_id, state, expires_at);

CREATE TABLE IF NOT EXISTS memory_v2.source_link (
    id             UUID         PRIMARY KEY,
    tenant_id      VARCHAR(64)  NOT NULL,
    user_id        VARCHAR(64)  NOT NULL,
    parent_kind    VARCHAR(32)  NOT NULL,
    parent_id      VARCHAR(128) NOT NULL,
    parent_version INT          NOT NULL DEFAULT 1,
    derived_kind   VARCHAR(32)  NOT NULL,
    derived_id     VARCHAR(128) NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_v2_source_link_parent
    ON memory_v2.source_link (tenant_id, user_id, parent_kind, parent_id);
CREATE INDEX IF NOT EXISTS idx_v2_source_link_derived
    ON memory_v2.source_link (tenant_id, user_id, derived_kind, derived_id);

CREATE TABLE IF NOT EXISTS memory_v2.job (
    id             UUID         PRIMARY KEY,
    kind           VARCHAR(32)  NOT NULL,
    tenant_id      VARCHAR(64)  NOT NULL,
    user_id        VARCHAR(64)  NOT NULL,
    entity_id      UUID         NOT NULL,
    source_version INT          NOT NULL DEFAULT 0,
    dedup_key      VARCHAR(128) NOT NULL,
    state          VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    next_run       TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    lease_until    TIMESTAMPTZ  NULL,
    attempt        INT          NOT NULL DEFAULT 0,
    error_code     VARCHAR(64)  NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_v2_job_dedup UNIQUE (dedup_key),
    CONSTRAINT ck_v2_job_state CHECK (state IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED'))
);

CREATE INDEX IF NOT EXISTS idx_v2_job_due
    ON memory_v2.job (state, next_run, lease_until)
    WHERE state IN ('PENDING', 'RUNNING');
