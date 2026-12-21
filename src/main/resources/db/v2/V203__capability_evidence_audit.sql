-- V203: 能力登记、查询证据、幂等回执、审计与使用计量表
CREATE TABLE IF NOT EXISTS memory_v2.capability (
    intent              VARCHAR(64) NOT NULL,
    source_id           VARCHAR(64) NOT NULL,
    allowed_fields      JSONB       NOT NULL DEFAULT '[]'::jsonb,
    allowed_metrics     JSONB       NOT NULL DEFAULT '[]'::jsonb,
    freshness_limit_sec INT         NOT NULL DEFAULT 300,
    scope_rule          VARCHAR(64) NOT NULL DEFAULT 'DEPT_ALLOWED',
    version             INT         NOT NULL DEFAULT 1,
    enabled             BOOLEAN     NOT NULL DEFAULT FALSE,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (intent, source_id)
);

CREATE TABLE IF NOT EXISTS memory_v2.evidence (
    query_ref      UUID         PRIMARY KEY,
    turn_id        UUID         NOT NULL,
    tenant_id      VARCHAR(64)  NOT NULL,
    user_id        VARCHAR(64)  NOT NULL,
    source         VARCHAR(16)  NOT NULL,
    as_of          TIMESTAMPTZ  NOT NULL,
    scope          VARCHAR(32)  NOT NULL,
    filter_digest  VARCHAR(128) NOT NULL,
    filter_display VARCHAR(500) NOT NULL,
    scope_version  BIGINT       NOT NULL,
    rule_version   VARCHAR(128) NOT NULL,
    total          INT          NULL,
    returned       INT          NOT NULL,
    rows_cipher    TEXT         NOT NULL,
    expires_at     TIMESTAMPTZ  NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_v2_evidence_turn FOREIGN KEY (tenant_id, user_id, turn_id)
        REFERENCES memory_v2.turn (tenant_id, user_id, id) ON DELETE CASCADE,
    CONSTRAINT ck_v2_evidence_source CHECK (source IN ('DEMO', 'BUSINESS')),
    CONSTRAINT ck_v2_evidence_scope CHECK (scope IN ('DISPLAYED_IDS', 'FILTER_SET'))
);

CREATE INDEX IF NOT EXISTS idx_v2_evidence_turn
    ON memory_v2.evidence (tenant_id, user_id, turn_id);

CREATE TABLE IF NOT EXISTS memory_v2.request_receipt (
    id              UUID         PRIMARY KEY,
    tenant_id       VARCHAR(64)  NOT NULL,
    user_id         VARCHAR(64)  NOT NULL,
    operation       VARCHAR(32)  NOT NULL,
    request_key     VARCHAR(128) NOT NULL,
    body_hash       VARCHAR(128) NOT NULL,
    response_status INT          NOT NULL,
    result_json     JSONB        NOT NULL,
    expires_at      TIMESTAMPTZ  NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_v2_request_receipt UNIQUE (tenant_id, user_id, operation, request_key)
);

CREATE TABLE IF NOT EXISTS memory_v2.audit_event (
    id          UUID         PRIMARY KEY,
    tenant_id   VARCHAR(64)  NOT NULL,
    user_id     VARCHAR(64)  NOT NULL,
    actor       VARCHAR(64)  NOT NULL,
    event       VARCHAR(32)  NOT NULL,
    entity_ref  VARCHAR(128) NOT NULL,
    old_version INT          NULL,
    new_version INT          NULL,
    request_ref UUID         NULL,
    occurred_at TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_v2_audit_subject_time
    ON memory_v2.audit_event (tenant_id, user_id, occurred_at DESC);

CREATE TABLE IF NOT EXISTS memory_v2.memory_usage_log (
    id             UUID        PRIMARY KEY,
    turn_id        UUID        NOT NULL,
    tenant_id      VARCHAR(64) NOT NULL,
    user_id        VARCHAR(64) NOT NULL,
    item_id        UUID        NOT NULL,
    item_version   INT         NOT NULL,
    usage_kind     VARCHAR(32) NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_v2_usage_dedup UNIQUE (turn_id, item_id, item_version, usage_kind),
    CONSTRAINT ck_v2_usage_kind CHECK (usage_kind IN ('RETRIEVED', 'SENT', 'APPLIED', 'CITED'))
);
