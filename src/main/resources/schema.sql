-- ============================================================================
-- 1. 用户与权限底座（决定“你是谁、属于哪个租户、能看哪些部门的数据”）
-- ============================================================================
CREATE TABLE IF NOT EXISTS sys_user (
    -- 用户唯一标识（主键，如 u_zhangsan、工号或统一账号 ID）
                                        user_id       VARCHAR(64)  PRIMARY KEY,
    -- 所属租户/企业 ID（用于多租户数据隔离）
                                        tenant_id     VARCHAR(64)  NOT NULL,
    -- 用户展示名称（姓名或昵称，用于对话称呼与工单/审计展示）
                                        display_name  VARCHAR(100) NOT NULL,
    -- 允许访问的部门列表（如 "研发部,财务部" 或通配符 "*"，用于实时查询时的权限过滤）
                                        allowed_depts VARCHAR(255) NOT NULL,
    -- 用户记录创建时间（默认取当前数据库服务器时间）
                                        created_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- ============================================================================
-- 2. ⑤ 企业知识层（只读业务规则与流程定义，个人记忆/简称永远无法修改这里）
-- ============================================================================
CREATE TABLE IF NOT EXISTS biz_flow_def (
    -- 业务流程唯一编码（主键，如 FLOW_EXPENSE、FLOW_PROCUREMENT）
                                            flow_id       VARCHAR(32)  PRIMARY KEY,
    -- 流程标准官方名称（如 "费用报销审批流"）
                                            flow_name     VARCHAR(100) NOT NULL,
    -- 流程节点定义（PostgreSQL JSONB 格式，存储审批节点顺序、角色、流转条件等）
                                            stages_json   JSONB        NOT NULL,
    -- 流程超期判定规则说明（例如 "单节点停留超过 3 个工作日视为超期"）
                                            overdue_rule  VARCHAR(255) NOT NULL,
    -- 流程规则最后更新时间（默认取当前时间）
                                            updated_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- ============================================================================
-- 3. 实时业务事实层（动态业务工单数据，绝不存进记忆，每次必须实时查库）
-- ============================================================================
CREATE TABLE IF NOT EXISTS biz_ticket (
    -- 业务单据/工单唯一编号（主键，如 TK-20261217-001）
                                          ticket_id     VARCHAR(32)  PRIMARY KEY,
    -- 所属流程编码（外键关联 biz_flow_def.flow_id，保证单据对应有效流程定义）
                                          flow_id       VARCHAR(32)  NOT NULL REFERENCES biz_flow_def(flow_id),
    -- 当前所处审批/业务节点名称（如 "部门经理审批"、"财务复核"）
                                          stage_name    VARCHAR(100) NOT NULL,
    -- 单据所属部门（用于按 sys_user.allowed_depts 做行级权限过滤）
                                          dept          VARCHAR(64)  NOT NULL,
    -- 当前节点责任人/处理人姓名
                                          owner_name    VARCHAR(64)  NOT NULL,
    -- 当前已超期天数（未知/缺少计划日期时为 NULL，不得伪造 0）
                                          overdue_days  INT          NULL DEFAULT NULL,
    -- 工单状态（如 OPEN 进行中 / APPROVED 已通过 / REJECTED 已驳回 / CLOSED 已关闭，默认 OPEN）
                                          status        VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    -- 工单最新状态更新时间
                                          updated_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 联合索引：加速按“流程 + 部门 + 状态”实时统计与查询工单
CREATE INDEX IF NOT EXISTS idx_ticket_flow_dept ON biz_ticket (flow_id, dept, status);

-- ============================================================================
-- 4. ② 短期记忆 · 会话与任务工作状态（记录一次对话的上下文骨架与任务进度）
-- ============================================================================
CREATE TABLE IF NOT EXISTS agent_session (
    -- 会话唯一标识（主键，通常为 UUID）
                                             session_id         VARCHAR(64)  PRIMARY KEY,
    -- 所属租户 ID（用于多租户隔离）
                                             tenant_id          VARCHAR(64)  NOT NULL,
    -- 会话归属用户 ID（外键关联 sys_user.user_id）
                                             user_id            VARCHAR(64)  NOT NULL REFERENCES sys_user(user_id),
    -- 会话标题（前端侧边栏展示用，默认 '新对话'）
                                             title              VARCHAR(200) NOT NULL DEFAULT '新对话',
    -- 任务工作状态快照（JSONB 格式，默认 '{}'，保存当前进行中的流程、筛选条件、待确认参数等）
                                             working_state_json JSONB        NOT NULL DEFAULT '{}'::jsonb,
    -- 滚动历史摘要（当对话变长时，将早期已总结的消息压缩存放在这里，减少 Token 消耗）
                                             rolling_summary    TEXT         NOT NULL DEFAULT '',
    -- 是否已归档（TRUE 表示已归档隐藏，FALSE 表示活跃会话）
                                             is_archived        BOOLEAN      NOT NULL DEFAULT FALSE,
    -- 会话最近一次活跃/更新时间（用于左侧会话列表倒序排列）
                                             updated_at         TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 联合索引：按“租户 + 用户”快速拉取最近更新的会话列表（updated_at 倒序）
CREATE INDEX IF NOT EXISTS idx_session_user ON agent_session (tenant_id, user_id, updated_at DESC);

-- ============================================================================
-- 5. ② 短期记忆 · 消息明细表（保存每轮原始对话，并支持滑动窗口摘要标记）
-- ============================================================================
CREATE TABLE IF NOT EXISTS agent_message (
    -- 自增主键 ID（BIGSERIAL 自动递增，天然反映消息先后顺序）
                                             id             BIGSERIAL   PRIMARY KEY,
    -- 所属会话 ID（外键关联 agent_session.session_id，会话删除时级联删除其全部消息）
                                             session_id     VARCHAR(64) NOT NULL REFERENCES agent_session(session_id) ON DELETE CASCADE,
    -- 消息发送角色（如 user 用户 / assistant 助手 / system 系统 / tool 工具返回）
                                             role           VARCHAR(16) NOT NULL,
    -- 消息正文内容
                                             content        TEXT        NOT NULL,
    -- 是否已被压缩进会话的 rolling_summary（FALSE 表示仍在当前滑动窗口内，TRUE 表示已摘要归并）
                                             is_summarized  BOOLEAN     NOT NULL DEFAULT FALSE,
    -- 消息创建时间
                                             created_at     TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 联合索引：按会话 ID 和自增 id 顺序高效读取最近 N 条消息（滑动窗口查询）
CREATE INDEX IF NOT EXISTS idx_message_session ON agent_message (session_id, id);

-- ============================================================================
-- 6. ③ 长期个人记忆 · Memobase 槽位模型 + Memori 热度衰减字段
-- ============================================================================
CREATE TABLE IF NOT EXISTS agent_user_memory (
    -- 记忆条目自增主键 ID
                                                 id            BIGSERIAL    PRIMARY KEY,
    -- 所属租户 ID（多租户隔离）
                                                 tenant_id     VARCHAR(64)  NOT NULL,
    -- 记忆归属用户 ID（外键关联 sys_user.user_id，个人记忆仅对本人有效）
                                                 user_id       VARCHAR(64)  NOT NULL REFERENCES sys_user(user_id),
    -- 记忆大类（PREFERENCE 个人偏好 | ALIAS 业务简称映射 | EXPERIENCE 排障/处理经验）
                                                 memory_type   VARCHAR(32)  NOT NULL,
    -- 槽位主题分类（如 output_format 输出格式 | flow_alias 流程别名 | troubleshoot_sop 排障步骤）
                                                 slot_topic    VARCHAR(64)  NOT NULL,
    -- 记忆槽位键（同一用户下唯一，用于覆盖更新，例如 "alias:报销" 或 "pref:reply_style"）
                                                 memory_key    VARCHAR(128) NOT NULL,
    -- 记忆具体内容/值（如 "报销 -> FLOW_EXPENSE" 或 "优先用 Markdown 表格输出"）
                                                 memory_value  TEXT         NOT NULL,
    -- 生效范围引用（默认 'GLOBAL' 全局生效，也可绑定到特定 flow_id 如 'FLOW_EXPENSE' 按需召回）
                                                 scope_ref     VARCHAR(64)  NOT NULL DEFAULT 'GLOBAL',
    -- 是否常驻注入提示词（TRUE 表示每次对话必带，FALSE 表示按 scope_ref 或相关度按需检索）
                                                 is_always_on  BOOLEAN      NOT NULL DEFAULT FALSE,
    -- 触发生成/更新该记忆时的原始用户消息（方便溯源和前端展示记忆来源）
                                                 source_msg    TEXT         NOT NULL DEFAULT '',
    -- 累计命中/使用次数（热度指标，用于衡量记忆重要度与排序）
                                                 hit_count     INT          NOT NULL DEFAULT 0,
    -- 最近一次被召回使用的时间（用于时间衰减计算，长期未用则降低权重）
                                                 last_used_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 该记忆条目最后修改时间
                                                 updated_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- 唯一约束：保证同一租户下的同一用户，同一个 memory_key 只保留唯一槽位（实现幂等更新）
                                                 CONSTRAINT uk_user_memory_slot UNIQUE (tenant_id, user_id, memory_key)
);
-- 联合索引：加速会话开始时按“租户 + 用户 + 是否常驻 + 作用域”快速加载记忆
CREATE INDEX IF NOT EXISTS idx_memory_push ON agent_user_memory (tenant_id, user_id, is_always_on, scope_ref);

-- ============================================================================
-- 7. 记忆变更审计流水（参考 Mem0 设计：追踪记忆增删改变化 + 支持一键回滚）
-- ============================================================================
CREATE TABLE IF NOT EXISTS agent_memory_audit (
    -- 审计流水自增主键 ID
                                                  id             BIGSERIAL    PRIMARY KEY,
    -- 关联的长期记忆 ID（对应 agent_user_memory.id，允许为空以防原记录被物理删除后仍保留审计）
                                                  memory_id      BIGINT       NULL,
    -- 所属租户 ID
                                                  tenant_id      VARCHAR(64)  NOT NULL,
    -- 被变更记忆所属的用户 ID
                                                  user_id        VARCHAR(64)  NOT NULL,
    -- 发生变更的记忆槽位键（冗余保存 memory_key，便于记忆被删除后依然能按 key 追溯或回滚）
                                                  memory_key     VARCHAR(128) NOT NULL,
    -- 变更事件类型（ADD 新增 | UPDATE 修改 | DELETE 删除 | ROLLBACK 回滚）
                                                  event          VARCHAR(16)  NOT NULL,
    -- 变更前的旧值（ADD 新增时为 NULL）
                                                  old_value      TEXT         NULL,
    -- 变更后的新值（DELETE 删除时为 NULL）
                                                  new_value      TEXT         NULL,
    -- 操作来源类型（AGENT_TOOL 表示由大模型工具自动写入 | USER_UI 表示用户在界面手动编辑或回滚）
                                                  operator_type  VARCHAR(32)  NOT NULL,
    -- 触发本次记忆变更的原始对话/操作说明（默认空字符串）
                                                  source_msg     TEXT         NOT NULL DEFAULT '',
    -- 审计记录产生时间
                                                  created_at     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 联合索引：按“租户 + 用户 + 时间倒序”快速查询用户的记忆变更历史
CREATE INDEX IF NOT EXISTS idx_audit_user ON agent_memory_audit (tenant_id, user_id, created_at DESC);