-- ============================================================================
-- 演示环境隔离数据（仅在 demo profile 下通过 data-demo.sql 显式加载；生产环境绝不执行）
-- ============================================================================
INSERT INTO sys_user (user_id, tenant_id, display_name, allowed_depts)
VALUES
    ('zhangsan', 'ebpm_corp', '张三（研发部负责人）', '研发部,架构组'),
    ('lisi',     'ebpm_corp', '李四（采购部专员）',   '采购部')
    ON CONFLICT (user_id) DO NOTHING;

INSERT INTO biz_flow_def (flow_id, flow_name, stages_json, overdue_rule)
VALUES
    ('P02', '系统开发流程', CAST('["需求评审","系统架构设计","研发实现","上线发布"]' AS jsonb),
     '超过环节计划完成时间满 1 天即判定为滞后；状态为 OPEN 表示未办结'),
    ('P05', '采购审批流程', CAST('["采购立项","供应商资质审核","比价定标","合同签署"]' AS jsonb),
     '超过环节计划完成时间满 2 天判定为滞后；金额超 50 万需财务复核')
    ON CONFLICT (flow_id) DO NOTHING;

INSERT INTO biz_ticket (ticket_id, flow_id, stage_name, dept, owner_name, overdue_days, status)
VALUES
    ('JG-008', 'P02', '系统架构设计',   '研发部', '王工',   12, 'OPEN'),
    ('JG-003', 'P02', '系统架构设计',   '研发部', '陈工',    9, 'OPEN'),
    ('JG-006', 'P02', '系统架构设计',   '架构组', '刘工',    7, 'OPEN'),
    ('JG-001', 'P02', '系统架构设计',   '研发部', '赵工',    6, 'OPEN'),
    ('JG-010', 'P02', '系统架构设计',   '研发部', '周工',    5, 'OPEN'),
    ('JG-009', 'P02', '系统架构设计',   '架构组', '吴工',    4, 'OPEN'),
    ('JG-004', 'P02', '系统架构设计',   '研发部', '郑工',    3, 'OPEN'),
    ('JG-007', 'P02', '系统架构设计',   '研发部', '王工',    2, 'OPEN'),
    ('JG-002', 'P02', '系统架构设计',   '架构组', '冯工',    2, 'OPEN'),
    ('JG-005', 'P02', '系统架构设计',   '研发部', '陈工',    1, 'OPEN'),
    ('CG-001', 'P05', '供应商资质审核', '采购部', '孙经理',  8, 'OPEN'),
    ('CG-002', 'P05', '供应商资质审核', '采购部', '李四',    3, 'OPEN')
    ON CONFLICT (ticket_id) DO NOTHING;
