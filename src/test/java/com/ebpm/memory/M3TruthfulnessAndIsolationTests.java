package com.ebpm.memory;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.service.DemoTicketService;
import com.ebpm.memory.v2.controller.V2ExceptionHandler;
import com.ebpm.memory.v2.controller.V2MemoryController;
import com.ebpm.memory.v2.controller.V2SessionController;
import com.ebpm.memory.v2.controller.V2TurnController;
import com.ebpm.memory.v2.engine.FocusReducer;
import com.ebpm.memory.v2.engine.IntentGuard;
import com.ebpm.memory.v2.engine.MemoryEngine;
import com.ebpm.memory.v2.engine.MemoryEngineModels.*;
import com.ebpm.memory.v2.engine.MemoryReader;
import com.ebpm.memory.v2.engine.MemoryResolver;
import com.ebpm.memory.v2.engine.ResultRenderer;
import com.ebpm.memory.v2.gateway.BusinessTicketGateway;
import com.ebpm.memory.v2.gateway.DemoTicketGateway;
import com.ebpm.memory.v2.gateway.TicketGateway;
import com.ebpm.memory.v2.model.V2Dtos.*;
import com.ebpm.memory.v2.service.ArchiveService;
import com.ebpm.memory.v2.service.CapabilityRegistry;
import com.ebpm.memory.v2.service.CommitService;
import com.ebpm.memory.v2.service.MemoryDecisionService;
import com.ebpm.memory.v2.service.StepPlannerClient;
import com.ebpm.memory.v2.service.SubjectAccessGuard;
import com.ebpm.memory.v2.service.TurnCoordinator;
import com.ebpm.memory.v2.service.TurnWorker;
import com.ebpm.memory.v2.service.V2ApiException;
import com.ebpm.memory.v2.service.V2SchemaMigrationService;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M3 空库与业务真实性回归测试（T01–T08）：
 * - T01: 0/1/19/20/21/50/53 边界与上游 total=null（全集总数未知）保留；
 * - T02: 月初/月末、季度切换与多时区（Asia/Shanghai vs UTC）左闭右开边界；
 * - T03/T07: 业务源断开 UNAVAILABLE、空集 EMPTY、部分明细覆盖、空记忆 NO_RECORD（无演示回退）；
 * - T04: 查询后状态变更、局部/全集重查与空集清焦点；
 * - T05: 缺少计划日期与 NULL 滞后天数不编造 0；
 * - T06: 全新正式环境首次启动与重启无演示数据或虚构会话；
 * - T08: 回退冻结（acceptNewWrites=false）停止新写但完成已受理轮次。
 */
class M3TruthfulnessAndIsolationTests {

    private static final String TENANT = "ebpm_corp";
    private static final UserContext ZHANGSAN = new UserContext(TENANT, "zhangsan", "张三", List.of("研发部", "架构组"));
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @AfterEach
    void cleanup() {
        UserContextHolder.clear();
    }

    @Test
    void t01UnknownTotalPartialRowsAndT05MissingDueDateDoNotFabricate() {
        ResultRenderer renderer = new ResultRenderer();
        FocusReducer focusReducer = new FocusReducer();
        TurnContext ctx = new TurnContext(
                TENANT, "zhangsan", "张三", ZHANGSAN.allowedDepts(), SHANGHAI, 1L, 1L,
                UUID.randomUUID(), 0, UUID.randomUUID(), "NORMAL", "AUTO", "列出P02工单",
                new PageDto("P02", null, "CREATED_AT", "ALL", null), List.of("tickets.list"), Clock.systemUTC()
        );
        TicketGateway.TicketQueryCriteria criteria = new TicketGateway.TicketQueryCriteria(
                TENANT, "zhangsan", ZHANGSAN.allowedDepts(), SHANGHAI, "P02", null, "OPEN",
                "CREATED_AT", "ALL", null, 20, "LIST", Clock.systemUTC()
        );
        ExecuteQuery eq = new ExecuteQuery(criteria, "FILTER_SET", "系统开发流程(P02)", 20, "平台默认上限", null, null, List.of(), List.of(), List.of());

        // T01 + T05: 上游 total=null 且首条记录缺少计划日期与滞后天数（overdueDays=null, dueAt=null）
        List<TicketRowDto> rows = List.of(
                new TicketRowDto("JG-901", "P02", "需求评审", "OPEN", null, "王工", null),
                new TicketRowDto("JG-902", "P02", "系统架构设计", "OPEN", 3, "陈工", "2026-12-18T10:00:00+08:00")
        );
        TicketGateway.TicketQueryResult unknownTotalQr = new TicketGateway.TicketQueryResult(
                TicketGateway.QueryOutcome.OK, "BUSINESS", "biz-v2", OffsetDateTime.now(ZoneOffset.UTC),
                null, rows, null, null
        );
        ExecutionOutcome outcome = new ExecutionOutcome(UUID.randomUUID(), unknownTotalQr);
        WorkingStateV2 nextWs = focusReducer.reduce(WorkingStateV2.empty(), eq, outcome);
        assertThat(nextWs.lastTotal()).isNull();
        assertThat(nextWs.focusTicketIds()).containsExactly("JG-901", "JG-902");

        TurnDelta delta = renderer.buildDelta(ctx, eq, outcome, nextWs, null, "fd", "[]", List.of());
        assertThat(delta.text()).contains("全集总数未知");
        assertThat(delta.text()).contains("本次列出 2 条");
        assertThat(delta.text()).doesNotContain("滞后 0 天");

        // T03: 上游返回部分明细（total=53, rows.size=5）明确展示实际覆盖范围
        List<TicketRowDto> fiveRows = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            fiveRows.add(new TicketRowDto("JG-80" + i, "P02", "需求评审", "OPEN", i, "王工", null));
        }
        TicketGateway.TicketQueryResult partialQr = new TicketGateway.TicketQueryResult(
                TicketGateway.QueryOutcome.OK, "BUSINESS", "biz-v2", OffsetDateTime.now(ZoneOffset.UTC),
                53, fiveRows, null, null
        );
        TurnDelta partialDelta = renderer.buildDelta(ctx, eq, new ExecutionOutcome(UUID.randomUUID(), partialQr), nextWs, null, "fd", "[]", List.of());
        assertThat(partialDelta.text()).contains("共 53 条，本次列出 5 条");
        assertThat(partialDelta.evidence().total()).isEqualTo(53);
        assertThat(partialDelta.evidence().returned()).isEqualTo(5);
    }

    @Test
    void t01ToT08PostgresEndToEndTruthfulnessEmptyProdAndWriteFreeze() throws Exception {
        // T06: 全新正式环境首次启动与重启，无演示账号、工单或虚构会话
        String prodDb = "m3_prod_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try (HikariDataSource ds = createIsolatedDatabase(prodDb)) {
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            EbpmProperties prodProps = new EbpmProperties();
            prodProps.getApp().setMode("prod");
            prodProps.getDemo().setEnabled(false);

            V2SchemaMigrationService migrator = new V2SchemaMigrationService(ds, jdbc, prodProps);
            migrator.migrate();
            migrator.migrate(); // 模拟重启后再次校验

            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.subject_principal", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.session", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.memory_item", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT to_regclass('biz_ticket')", String.class)).isNull();

            BusinessTicketGateway bizGw = new BusinessTicketGateway();
            assertThat(bizGw.isAvailable()).isFalse();
            assertThat(bizGw.findFlows(TENANT, null, null)).isEmpty();
            assertThat(bizGw.query(new TicketGateway.TicketQueryCriteria(
                    TENANT, "u1", List.of("研发部"), SHANGHAI, "P02", null, "OPEN",
                    "CREATED_AT", "ALL", null, 20, "LIST", Clock.systemUTC()
            )).outcome()).isEqualTo(TicketGateway.QueryOutcome.UNAVAILABLE);
        } finally {
            dropDatabaseQuietly(prodDb);
        }

        // T01, T02, T04, T05, T08 在独立 PostgreSQL 验证
        String dbName = "m3_demo_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try (HikariDataSource ds = createIsolatedDatabase(dbName)) {
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            ObjectMapper mapper = new ObjectMapper();

            ResourceDatabasePopulator demoSeed = new ResourceDatabasePopulator();
            demoSeed.addScript(new ClassPathResource("schema.sql"));
            demoSeed.addScript(new ClassPathResource("data-demo.sql"));
            demoSeed.setSqlScriptEncoding("UTF-8");
            demoSeed.execute(ds);

            EbpmProperties props = new EbpmProperties();
            props.getApp().setMode("demo");
            props.getDemo().setEnabled(true);
            props.getAuth().setMode("dev-header");
            props.getAuth().setAllowDevHeader(true);
            props.getPrivateMode().setEnabled(true);
            props.getPrivateMode().setBizZeroRetentionVerified(true);
            props.getSecurity().setEncryptionKey("m3-test-encryption-key-2026");

            new V2SchemaMigrationService(ds, jdbc, props).migrate();

            DemoTicketGateway gateway = new DemoTicketGateway(jdbc, mapper);

            // T01: 构造 53 条可查工单，校验 0 / 1 / 19 / 20 / 21 / 50 / 53 上限与真实总数
            for (int i = 100; i < 143; i++) {
                jdbc.update("INSERT INTO biz_ticket (ticket_id, flow_id, stage_name, dept, owner_name, overdue_days, status) VALUES (?, 'P02', '系统架构设计', '研发部', '测试员', 1, 'OPEN')",
                        "JG-" + i);
            }
            Clock utcClock = Clock.fixed(Instant.parse("2026-10-15T12:00:00Z"), ZoneOffset.UTC);
            for (int lim : List.of(1, 19, 20, 21, 50)) {
                var qr = gateway.query(new TicketGateway.TicketQueryCriteria(
                        TENANT, "zhangsan", ZHANGSAN.allowedDepts(), SHANGHAI, "P02", null, "OPEN",
                        "CREATED_AT", "ALL", null, lim, "LIST", utcClock
                ));
                assertThat(qr.total()).isEqualTo(53);
                assertThat(qr.rows()).hasSize(lim);
            }
            assertThat(gateway.query(new TicketGateway.TicketQueryCriteria(
                    TENANT, "zhangsan", ZHANGSAN.allowedDepts(), SHANGHAI, "P02", null, "CLOSED",
                    "CREATED_AT", "ALL", null, 20, "LIST", utcClock
            )).outcome()).isEqualTo(TicketGateway.QueryOutcome.EMPTY);

            // T02: 季度切换与多时区（UTC 2026-09-30 16:05 = 上海 2026-10-01 00:05 属 Q4；UTC 下仍属 Q3）
            jdbc.update("UPDATE biz_ticket SET created_at = '2026-09-30T16:05:00Z'::timestamptz WHERE ticket_id = 'JG-001'");
            jdbc.update("UPDATE biz_ticket SET created_at = '2026-09-30T15:55:00Z'::timestamptz WHERE ticket_id = 'JG-002'");
            var shanghaiQ4 = gateway.query(new TicketGateway.TicketQueryCriteria(
                    TENANT, "zhangsan", ZHANGSAN.allowedDepts(), SHANGHAI, "P02", null, "OPEN",
                    "CREATED_AT", "CURRENT_QUARTER", List.of("JG-001", "JG-002"), 10, "LIST", utcClock
            ));
            assertThat(shanghaiQ4.rows()).extracting(TicketRowDto::ticketId).containsExactly("JG-001");
            var utcQ4 = gateway.query(new TicketGateway.TicketQueryCriteria(
                    TENANT, "zhangsan", ZHANGSAN.allowedDepts(), ZoneOffset.UTC, "P02", null, "OPEN",
                    "CREATED_AT", "CURRENT_QUARTER", List.of("JG-001", "JG-002"), 10, "LIST", utcClock
            ));
            assertThat(utcQ4.outcome()).isEqualTo(TicketGateway.QueryOutcome.EMPTY);

            // T05: 实际启动后的演示库结构直接支持省略 overdue_days 与 due_at（不修改表结构），且不编造 0；保留显式 0
            jdbc.update("INSERT INTO biz_ticket (ticket_id, flow_id, stage_name, dept, owner_name, status) VALUES ('JG-NODUE', 'P02', '需求评审', '研发部', '无期工', 'OPEN')");
            jdbc.update("INSERT INTO biz_ticket (ticket_id, flow_id, stage_name, dept, owner_name, overdue_days, status) VALUES ('JG-ZERO', 'P02', '需求评审', '研发部', '准时工', 0, 'OPEN')");
            var nodueRes = gateway.query(new TicketGateway.TicketQueryCriteria(
                    TENANT, "zhangsan", ZHANGSAN.allowedDepts(), SHANGHAI, "P02", null, "OPEN",
                    "CREATED_AT", "ALL", List.of("JG-008", "JG-ZERO", "JG-NODUE"), 10, "LIST", utcClock
            ));
            assertThat(nodueRes.rows().get(0).ticketId()).isEqualTo("JG-008");
            assertThat(nodueRes.rows().get(1).ticketId()).isEqualTo("JG-ZERO");
            assertThat(nodueRes.rows().get(1).overdueDays()).isZero();
            assertThat(nodueRes.rows().get(2).ticketId()).isEqualTo("JG-NODUE");
            assertThat(nodueRes.rows().get(2).overdueDays()).isNull();
            assertThat(nodueRes.rows().get(2).dueAt()).isNull();

            // 组装 Coordinator / Worker / Controllers
            CipherService cipher = new CipherService(props);
            CapabilityRegistry capReg = new CapabilityRegistry(jdbc, gateway, props, mapper);
            MemoryReader memReader = new MemoryReader(jdbc, cipher);
            MemoryResolver resolver = new MemoryResolver(new IntentGuard());
            MemoryEngine engine = new MemoryEngine(memReader, resolver, new FocusReducer(), new ResultRenderer(), gateway, cipher, mapper, capReg);
            CommitService commitService = new CommitService(jdbc, cipher, mapper);
            SubjectAccessGuard accessGuard = new SubjectAccessGuard(jdbc);
            MemoryDecisionService decisionService = new MemoryDecisionService(jdbc, tx, cipher, mapper, gateway);
            ArchiveService archiveService = new ArchiveService(jdbc, tx, cipher, mapper);

            AtomicReference<StepPlannerClient> plannerRef = new AtomicReference<>();
            StepPlannerClient delegatingPlanner = req -> plannerRef.get().decideStep(req);
            TurnCoordinator coordinator = new TurnCoordinator(
                    jdbc, tx, cipher, mapper, props, capReg, engine, delegatingPlanner, gateway, accessGuard
            );
            TurnWorker worker = new TurnWorker(
                    jdbc, tx, props, cipher, mapper, capReg, engine, coordinator, commitService, accessGuard
            );

            // T04: 查询 -> 办结工单 -> 重查显示最新状态 -> 再查空集清除旧焦点
            ReceiptDto q1 = coordinator.submitTurn(ZHANGSAN, "m3-t04-q1-000001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "看下JG-001",
                            new PageDto("P02", null, "CREATED_AT", "ALL", List.of("JG-001"))));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                            new PageDto("P02", null, "CREATED_AT", "ALL", List.of("JG-001")),
                            null, null, "DISPLAYED_IDS", null, null, "LIST",
                            new QueryBasisDto(
                                    new QueryOriginDto("USER", "看下", null),
                                    new QueryOriginDto("PAGE", null, null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null,
                                    new QueryOriginDto("PAGE", null, null),
                                    new QueryOriginDto("PAGE", null, null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null, null
                            ),
                            null, null, null, null),
                    List.of(), List.of(), 80, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(coordinator.getTurnStatus(ZHANGSAN, q1.turnId()).result().evidence().rows().getFirst().status()).isEqualTo("OPEN");

            DemoTicketService demoSvc = new DemoTicketService(jdbc);
            jdbc.update("UPDATE biz_ticket SET status = 'CLOSED', closed_at = CURRENT_TIMESTAMP WHERE ticket_id = 'JG-001'");
            ReceiptDto q2 = coordinator.submitTurn(ZHANGSAN, "m3-t04-q2-000002",
                    new TurnRequestDto(q1.sessionId(), 1, "NORMAL", "AUTO", "再核对那条", null));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                            new PageDto("P02", null, "CREATED_AT", "ALL", req.focusTicketIds()),
                            null, null, "DISPLAYED_IDS", null, null, "LIST",
                            new QueryBasisDto(
                                    new QueryOriginDto("USER", "核对", null),
                                    new QueryOriginDto("FOCUS", null, null),
                                    new QueryOriginDto("FOCUS", null, null),
                                    null,
                                    new QueryOriginDto("FOCUS", null, null),
                                    new QueryOriginDto("FOCUS", null, null),
                                    new QueryOriginDto("FOCUS", null, null),
                                    null, null
                            ),
                            null, null, null, null),
                    List.of(), List.of(), 80, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(coordinator.getTurnStatus(ZHANGSAN, q2.turnId()).result().evidence().rows().getFirst().status()).isEqualTo("CLOSED");

            // 再查空集合（不存在的单号），清空旧焦点
            ReceiptDto q3 = coordinator.submitTurn(ZHANGSAN, "m3-t04-q3-000003",
                    new TurnRequestDto(q1.sessionId(), 2, "NORMAL", "AUTO", "查JG-NOT-EXIST",
                            new PageDto("P02", null, "CREATED_AT", "ALL", List.of("JG-NOT-EXIST"))));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                            new PageDto("P02", null, "CREATED_AT", "ALL", List.of("JG-NOT-EXIST")),
                            null, null, "DISPLAYED_IDS", null, null, "LIST",
                            new QueryBasisDto(
                                    new QueryOriginDto("USER", "查", null),
                                    new QueryOriginDto("PAGE", null, null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null,
                                    new QueryOriginDto("PAGE", null, null),
                                    new QueryOriginDto("PAGE", null, null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null, null
                            ),
                            null, null, null, null),
                    List.of(), List.of(), 80, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto q3Done = coordinator.getTurnStatus(ZHANGSAN, q3.turnId());
            assertThat(q3Done.result().verdict()).isEqualTo("EMPTY");
            UserContextHolder.set(ZHANGSAN);
            V2SessionController sessionController = new V2SessionController(jdbc, cipher, mapper, capReg, gateway, accessGuard, archiveService, props);
            @SuppressWarnings("unchecked")
            WorkingStateV2 wsAfterEmpty = (WorkingStateV2) sessionController.getSession(q1.sessionId()).get("workingState");
            assertThat(wsAfterEmpty.focusTicketIds()).isEmpty();

            // T04 全集统计防窄化：COUNT + FILTER_SET 混入上一页 20 个单号（FOCUS/PAGE）时必须澄清，不得把本页 19 条标成全集 VERIFIED
            List<String> page20 = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                page20.add(i == 0 ? "JG-001" : "JG-" + (100 + i));
            }
            Resolution countConflict = resolver.resolve(
                    new TurnContext(TENANT, "zhangsan", "张三", ZHANGSAN.allowedDepts(), SHANGHAI, 1L, 1L,
                            q1.sessionId(), 1, UUID.randomUUID(), "NORMAL", "AUTO", "当前流程全部未办结工单一共有多少条？",
                            new PageDto("P02", null, "CREATED_AT", "ALL", page20), List.of("tickets.count", "tickets.list"), Clock.systemUTC()),
                    new RecallSnapshot("", List.of(), new WorkingStateV2(page20, java.util.Map.of("flowId", "P02"), "FILTER_SET", 53, null, null, null, null), null, null, null, null),
                    new StepResponseDto(UUID.randomUUID(),
                            new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                                    new PageDto("P02", null, "CREATED_AT", "ALL", page20),
                                    "OPEN", null, "FILTER_SET", null, null, "COUNT",
                                    new QueryBasisDto(
                                            new QueryOriginDto("USER", "多少条", null),
                                            new QueryOriginDto("USER", "全部", null),
                                            new QueryOriginDto("PAGE", null, null),
                                            null,
                                            new QueryOriginDto("PAGE", null, null),
                                            new QueryOriginDto("PAGE", null, null),
                                            new QueryOriginDto("FOCUS", null, null),
                                            new QueryOriginDto("USER", "未办结", null),
                                            null
                                    ),
                                    null, null, null, null),
                            List.of(), List.of(), 80, "MEASURED", "v2"),
                    gateway.findFlows(TENANT, null, null), null, 3
            );
            assertThat(countConflict).isInstanceOf(Clarify.class);
            assertThat(((Clarify) countConflict).missing()).isEqualTo("SCOPE");

            // T03/T07 数据源异常时返回受控 UNAVAILABLE 提示，不报 INTERNAL_ERROR 或假零
            TicketGateway failingGateway = new TicketGateway() {
                @Override public boolean isAvailable() { return true; }
                @Override public String sourceType() { return "DEMO"; }
                @Override public TicketQueryResult query(TicketQueryCriteria criteria) {
                    throw new IllegalStateException("simulated db outage");
                }
                @Override public List<FlowCatalogEntry> findFlows(String tenantId, String flowId, String nameQuery) {
                    return gateway.findFlows(tenantId, flowId, nameQuery);
                }
            };
            TurnCoordinator outageCoordinator = new TurnCoordinator(
                    jdbc, tx, cipher, mapper, props, capReg, engine, delegatingPlanner, failingGateway, accessGuard
            );
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                            new PageDto("P02", null, "CREATED_AT", "ALL", null),
                            "OPEN", null, "FILTER_SET", null, null, "COUNT",
                            new QueryBasisDto(
                                    new QueryOriginDto("USER", "几条", null),
                                    new QueryOriginDto("USER", "全部", null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null,
                                    new QueryOriginDto("PAGE", null, null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null,
                                    new QueryOriginDto("USER", "未办结", null),
                                    null
                            ),
                            null, null, null, null),
                    List.of(), List.of(), 80, "MEASURED", "v2"));
            TurnDelta outageDelta = outageCoordinator.executeLoop(
                    new TurnContext(TENANT, "zhangsan", "张三", ZHANGSAN.allowedDepts(), SHANGHAI, 1L, 1L,
                            UUID.randomUUID(), 0, UUID.randomUUID(), "NORMAL", "AUTO", "全部未办结有几条",
                            new PageDto("P02", null, "CREATED_AT", "ALL", null), List.of("tickets.count"), Clock.systemUTC()),
                    new RecallSnapshot("", List.of(), WorkingStateV2.empty(), null, null, null, null),
                    Instant.now().plusSeconds(20)
            );
            assertThat(outageDelta.kind()).isEqualTo("NOTICE");
            assertThat(outageDelta.verdict()).isEqualTo("UNAVAILABLE");

            // T08: 回退演练：先受理一个轮次，再开启只读冻结（acceptNewWrites=false）；同键重放仍可取回原回执
            ReceiptDto acceptedBeforeFreeze = coordinator.submitTurn(ZHANGSAN, "m3-t08-accepted-0001",
                    new TurnRequestDto(q1.sessionId(), 3, "NORMAL", "AUTO", "冻结前已受理", null));
            props.getV2().setAcceptNewWrites(false);

            ReceiptDto replayedDuringFreeze = coordinator.submitTurn(ZHANGSAN, "m3-t08-accepted-0001",
                    new TurnRequestDto(q1.sessionId(), 3, "NORMAL", "AUTO", "冻结前已受理", null));
            assertThat(replayedDuringFreeze).isEqualTo(acceptedBeforeFreeze);

            // 新写入一律返回 503 SERVICE_FROZEN
            assertThatThrownBy(() -> coordinator.submitTurn(ZHANGSAN, "m3-t08-rejected-0002",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "冻结后新请求", null)))
                    .isInstanceOf(V2ApiException.class)
                    .satisfies(e -> assertThat(((V2ApiException) e).getCode()).isEqualTo("SERVICE_FROZEN"));

            V2MemoryController memoryController = new V2MemoryController(decisionService, props);
            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new V2TurnController(coordinator), sessionController, memoryController)
                    .setControllerAdvice(new V2ExceptionHandler())
                    .build();
            UserContextHolder.set(ZHANGSAN);
            mockMvc.perform(post("/api/v2/proposals/" + UUID.randomUUID() + "/decision")
                            .header("Idempotency-Key", "m3-t08-freeze-dec-0001")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"decision\":\"CONFIRM\",\"expectedMemoryVersion\":0}"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("SERVICE_FROZEN"));
            mockMvc.perform(delete("/api/v2/memories/" + UUID.randomUUID()))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("SERVICE_FROZEN"));
            mockMvc.perform(post("/api/v2/sessions/" + q1.sessionId() + "/archive")
                            .header("Idempotency-Key", "m3-t08-freeze-arch-0001")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedSessionVersion\":3}"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("SERVICE_FROZEN"));

            // 已受理的轮次仍可被 Worker 正常处理完成，且读接口可用
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("NOTICE", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "SOCIAL"),
                    List.of(), List.of(), 30, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(coordinator.getTurnStatus(ZHANGSAN, acceptedBeforeFreeze.turnId()).status()).isEqualTo("COMPLETED");
            mockMvc.perform(get("/api/v2/memories")).andExpect(status().isOk());
        } finally {
            dropDatabaseQuietly(dbName);
        }
    }

    private static HikariDataSource createIsolatedDatabase(String dbName) throws Exception {
        String pw = System.getenv("DB_PASSWORD");
        assertThat(pw).isNotBlank();
        try (Connection conn = DriverManager.getConnection("jdbc:postgresql://localhost:5432/postgres", "postgres", pw);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)");
            st.execute("CREATE DATABASE " + dbName);
        }
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:postgresql://localhost:5432/" + dbName);
        cfg.setUsername("postgres");
        cfg.setPassword(pw);
        cfg.setMaximumPoolSize(10);
        cfg.setMinimumIdle(2);
        return new HikariDataSource(cfg);
    }

    private static void dropDatabaseQuietly(String dbName) {
        String pw = System.getenv("DB_PASSWORD");
        if (pw == null || pw.isBlank()) return;
        try (Connection conn = DriverManager.getConnection("jdbc:postgresql://localhost:5432/postgres", "postgres", pw);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)");
        } catch (Exception ignored) {}
    }
}
