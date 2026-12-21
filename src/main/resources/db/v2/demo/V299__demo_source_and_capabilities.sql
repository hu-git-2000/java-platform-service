-- 演示数据源隔离扩展字段与能力登记（仅在 demo profile 下运行，绝不在生产运行）
ALTER TABLE biz_flow_def ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64) NOT NULL DEFAULT 'ebpm_corp';
ALTER TABLE biz_flow_def ADD COLUMN IF NOT EXISTS rule_version VARCHAR(64) NOT NULL DEFAULT 'demo-v1';
ALTER TABLE biz_flow_def ADD COLUMN IF NOT EXISTS supported_date_fields VARCHAR(128) NOT NULL DEFAULT 'CREATED_AT,DUE_AT,CLOSED_AT';

ALTER TABLE biz_ticket ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64) NOT NULL DEFAULT 'ebpm_corp';
ALTER TABLE biz_ticket ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE biz_ticket ADD COLUMN IF NOT EXISTS due_at TIMESTAMPTZ NULL;
ALTER TABLE biz_ticket ADD COLUMN IF NOT EXISTS closed_at TIMESTAMPTZ NULL;
ALTER TABLE biz_ticket ALTER COLUMN overdue_days DROP NOT NULL;
ALTER TABLE biz_ticket ALTER COLUMN overdue_days DROP DEFAULT;

UPDATE biz_ticket
SET due_at = CURRENT_TIMESTAMP - make_interval(days => overdue_days)
WHERE due_at IS NULL AND overdue_days > 0;

INSERT INTO memory_v2.subject_principal (tenant_id, user_id, display_name, allowed_depts, zone_id, permission_version, memory_epoch)
SELECT tenant_id, user_id, display_name, allowed_depts, 'Asia/Shanghai', 1, 1
FROM sys_user
ON CONFLICT (tenant_id, user_id) DO UPDATE SET
    display_name = EXCLUDED.display_name,
    allowed_depts = EXCLUDED.allowed_depts;

INSERT INTO memory_v2.capability (intent, source_id, allowed_fields, allowed_metrics, freshness_limit_sec, scope_rule, version, enabled)
VALUES
    ('tickets.count', 'DEMO', '["flowId","stageId","dateField","period","status","selectedTicketIds"]'::jsonb, '["COUNT"]'::jsonb, 300, 'DEPT_ALLOWED', 1, TRUE),
    ('tickets.list', 'DEMO', '["flowId","stageId","dateField","period","status","selectedTicketIds","limit"]'::jsonb, '["LIST","OWNER","OVERDUE_DAYS","STATUS","DUE_DATE"]'::jsonb, 300, 'DEPT_ALLOWED', 1, TRUE),
    ('flow.read', 'DEMO', '["flowId","name","stages","overdueRule"]'::jsonb, '["FLOW_RULE","FLOW_STAGES"]'::jsonb, 3600, 'TENANT_ALLOWED', 1, TRUE),
    ('memory.preference.read', 'MEMORY_V2', '["key","scope","value"]'::jsonb, '["PREFERENCE"]'::jsonb, 3600, 'SUBJECT_OWNED', 1, TRUE),
    ('memory.alias.read', 'MEMORY_V2', '["key","scope","targetFlowId","targetStageId"]'::jsonb, '["ALIAS"]'::jsonb, 3600, 'SUBJECT_OWNED', 1, TRUE),
    ('memory.experience.read', 'MEMORY_V2', '["query","alternatives"]'::jsonb, '["EXPERIENCE_QUOTE"]'::jsonb, 3600, 'SUBJECT_OWNED', 1, TRUE),
    ('memory.archive.read', 'MEMORY_V2', '["query","alternatives"]'::jsonb, '["MESSAGE_QUOTE"]'::jsonb, 3600, 'SUBJECT_OWNED', 1, TRUE),
    ('memory.propose', 'MEMORY_V2', '["operation","type","key","scope","value","sourceExcerpt"]'::jsonb, '["CREATE","REPLACE","REVOKE"]'::jsonb, 3600, 'SUBJECT_OWNED', 1, TRUE)
ON CONFLICT (intent, source_id) DO UPDATE SET
    allowed_fields = EXCLUDED.allowed_fields,
    allowed_metrics = EXCLUDED.allowed_metrics,
    enabled = EXCLUDED.enabled;
