package com.ebpm.memory;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.v2.controller.V2ExceptionHandler;
import com.ebpm.memory.v2.controller.V2MemoryController;
import com.ebpm.memory.v2.controller.V2SessionController;
import com.ebpm.memory.v2.controller.V2TurnController;
import com.ebpm.memory.v2.engine.FocusReducer;
import com.ebpm.memory.v2.engine.IntentGuard;
import com.ebpm.memory.v2.engine.MemoryEngine;
import com.ebpm.memory.v2.engine.MemoryEngineModels.RecallSnapshot;
import com.ebpm.memory.v2.engine.MemoryEngineModels.TurnContext;
import com.ebpm.memory.v2.engine.MemoryReader;
import com.ebpm.memory.v2.engine.MemoryResolver;
import com.ebpm.memory.v2.engine.ResultRenderer;
import com.ebpm.memory.v2.gateway.DemoTicketGateway;
import com.ebpm.memory.v2.model.V2Dtos.*;
import com.ebpm.memory.v2.service.ArchiveService;
import com.ebpm.memory.v2.service.CapabilityRegistry;
import com.ebpm.memory.v2.service.CommitService;
import com.ebpm.memory.v2.service.MemoryDecisionService;
import com.ebpm.memory.v2.service.StepPlannerClient;
import com.ebpm.memory.v2.service.SubjectAccessGuard;
import com.ebpm.memory.v2.service.SummaryClient;
import com.ebpm.memory.v2.service.SummaryJobWorker;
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
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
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
 * M2 端到端 PostgreSQL 集成测试：
 * - M04 / M05：提案拒绝、确认版本演进、并发旧版本冲突（409）、幂等重复点击不新增版本或审计；
 * - M06 / M07 / M14：个人别名教学/确认/新会话召回/撤销/删除立即不可读与清理回执，以及热度计量准确不重复；
 * - M01 / M02 / M08 / M09 / M10：空会话拒归档、READ_ONLY 排除归档、滚动摘要单调游标、重开/失败重试与跨会话归档召回。
 */
class M2MemoryAndArchiveTests {

    private static final String TENANT = "ebpm_corp";
    private static final UserContext ZHANGSAN = new UserContext(TENANT, "zhangsan", "张三", List.of("研发部", "架构组"));
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @AfterEach
    void cleanup() {
        UserContextHolder.clear();
    }

    @Test
    void m2ProposalLifecycleMemoryVersioningUsageAndArchivePipeline() throws Exception {
        String dbName = "m2_demo_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
            props.getSecurity().setEncryptionKey("m2-test-encryption-key-2026");
            props.getV2().setRollingSummaryTriggerMessages(4); // 2 turns (4 msgs) trigger rolling summary

            new V2SchemaMigrationService(ds, jdbc, props).migrate();

            DemoTicketGateway gateway = new DemoTicketGateway(jdbc, mapper);
            CipherService cipher = new CipherService(props);
            CapabilityRegistry capReg = new CapabilityRegistry(jdbc, gateway, props, mapper);
            MemoryReader memReader = new MemoryReader(jdbc, cipher);
            IntentGuard intentGuard = new IntentGuard();
            MemoryResolver resolver = new MemoryResolver(intentGuard);
            MemoryEngine engine = new MemoryEngine(memReader, resolver, new FocusReducer(), new ResultRenderer(), gateway, cipher, mapper, capReg);
            CommitService commitService = new CommitService(jdbc, cipher, mapper);
            SubjectAccessGuard accessGuard = new SubjectAccessGuard(jdbc);
            MemoryDecisionService decisionService = new MemoryDecisionService(jdbc, tx, cipher, mapper, gateway);
            ArchiveService archiveService = new ArchiveService(jdbc, tx, cipher, mapper);

            AtomicReference<StepPlannerClient> plannerRef = new AtomicReference<>();
            StepPlannerClient delegatingPlanner = req -> plannerRef.get().decideStep(req);
            AtomicReference<SummaryClient> summaryClientRef = new AtomicReference<>();
            SummaryClient delegatingSummarizer = req -> summaryClientRef.get().summarize(req);

            TurnCoordinator coordinator = new TurnCoordinator(
                    jdbc, tx, cipher, mapper, props, capReg, engine, delegatingPlanner, gateway, accessGuard
            );
            TurnWorker worker = new TurnWorker(
                    jdbc, tx, props, cipher, mapper, capReg, engine, coordinator, commitService, accessGuard
            );
            SummaryJobWorker summaryWorker = new SummaryJobWorker(
                    jdbc, tx, props, cipher, mapper, delegatingSummarizer, capReg, accessGuard
            );

            V2TurnController turnController = new V2TurnController(coordinator);
            V2SessionController sessionController = new V2SessionController(jdbc, cipher, mapper, capReg, gateway, accessGuard, archiveService);
            V2MemoryController memoryController = new V2MemoryController(decisionService);
            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(turnController, sessionController, memoryController)
                    .setControllerAdvice(new V2ExceptionHandler())
                    .build();

            // 1. M04：查询带提案（这次1条，以后5条）-> 拒绝后不写入 memory_item
            ReceiptDto m04Turn = coordinator.submitTurn(ZHANGSAN, "m2-m04-reject-0001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "以后默认每次看5条，这次只看1条",
                            new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                            new PageDto("P02", null, "CREATED_AT", "ALL", null),
                            null, 1, "FILTER_SET", null,
                            new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "5", null, null, "以后默认每次看5条"),
                            "LIST",
                            new QueryBasisDto(
                                    new QueryOriginDto("USER", "看", null),
                                    new QueryOriginDto("USER", "看", null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null,
                                    new QueryOriginDto("PAGE", null, null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null, null,
                                    new QueryOriginDto("USER", "这次只看1条", null)
                            ),
                            null, null, null, null),
                    List.of(), List.of(), 90, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto m04Done = coordinator.getTurnStatus(ZHANGSAN, m04Turn.turnId());
            assertThat(m04Done.result().evidence().returned()).isEqualTo(1);
            UUID rejectPropId = m04Done.result().proposal().proposalId();

            UserContextHolder.set(ZHANGSAN);
            mockMvc.perform(post("/api/v2/proposals/" + rejectPropId + "/decision")
                            .header("Idempotency-Key", "m2-reject-prop-key-0001")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"decision\":\"REJECT\",\"expectedMemoryVersion\":0}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("REJECTED"))
                    .andExpect(jsonPath("$.memoryId").doesNotExist());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.memory_item", Integer.class)).isZero();

            // 2. M05 + M14：两个针对 expectedMemoryVersion=0 的提案先后确认 + 重复点击幂等
            ReceiptDto propTurnA = coordinator.submitTurn(ZHANGSAN, "m2-m05-prop-a-0001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "以后默认每次看5条", null));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("PROPOSE", null, null, null, null, null, null, null, null, null, null, null,
                            new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "5", null, null, "以后默认每次看5条"),
                            null, null, null, null, null, null),
                    List.of(), List.of(), 60, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            UUID propAId = coordinator.getTurnStatus(ZHANGSAN, propTurnA.turnId()).result().proposal().proposalId();

            ReceiptDto propTurnB = coordinator.submitTurn(ZHANGSAN, "m2-m05-prop-b-0002",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "以后默认每次看6条", null));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("PROPOSE", null, null, null, null, null, null, null, null, null, null, null,
                            new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "6", null, null, "以后默认每次看6条"),
                            null, null, null, null, null, null),
                    List.of(), List.of(), 60, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            UUID propBId = coordinator.getTurnStatus(ZHANGSAN, propTurnB.turnId()).result().proposal().proposalId();

            // M14：新建提案不写 usage log
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.memory_usage_log", Integer.class)).isZero();

            ProposalDecisionReceiptDto confirmA = decisionService.decideProposal(
                    ZHANGSAN, propAId, "m2-confirm-prop-a-key-0001", new ProposalDecisionRequestDto("CONFIRM", 0));
            assertThat(confirmA.state()).isEqualTo("CONFIRMED");
            assertThat(confirmA.newVersion()).isEqualTo(1);
            int auditsAfterA = jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.audit_event", Integer.class);

            // 同键重复点击：返回相同结果，不增加版本或审计
            ProposalDecisionReceiptDto replayA = decisionService.decideProposal(
                    ZHANGSAN, propAId, "m2-confirm-prop-a-key-0001", new ProposalDecisionRequestDto("CONFIRM", 0));
            assertThat(replayA).isEqualTo(confirmA);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.audit_event", Integer.class)).isEqualTo(auditsAfterA);

            // 确认基于旧版本 v0 的 B 提案：必须 409 MEMORY_VERSION_CONFLICT
            assertThatThrownBy(() -> decisionService.decideProposal(
                    ZHANGSAN, propBId, "m2-confirm-prop-b-key-0002", new ProposalDecisionRequestDto("CONFIRM", 0)))
                    .isInstanceOf(V2ApiException.class)
                    .satisfies(e -> assertThat(((V2ApiException) e).getCode()).isEqualTo("MEMORY_VERSION_CONFLICT"));

            // M14：新会话应用并读取已确认偏好；重复 getTurnStatus 不重复写入 memory_usage_log
            ReceiptDto usePrefTurn = coordinator.submitTurn(ZHANGSAN, "m2-m14-use-pref-0001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "看下P02未办结工单",
                            new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                            new PageDto("P02", null, "CREATED_AT", "ALL", null),
                            "OPEN", null, "FILTER_SET", null, null, "LIST",
                            new QueryBasisDto(
                                    new QueryOriginDto("USER", "看下", null),
                                    new QueryOriginDto("USER", "工单", null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null,
                                    new QueryOriginDto("PAGE", null, null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null,
                                    new QueryOriginDto("USER", "未办结", null),
                                    null
                            ),
                            null, null, null, null),
                    List.of("p1"), List.of(), 70, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto prefUsed = coordinator.getTurnStatus(ZHANGSAN, usePrefTurn.turnId());
            assertThat(prefUsed.result().evidence().returned()).isEqualTo(5);
            int usageCount1 = jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.memory_usage_log WHERE turn_id = ?", Integer.class, usePrefTurn.turnId());
            assertThat(usageCount1).isGreaterThanOrEqualTo(2); // RETRIEVED + SENT + APPLIED
            coordinator.getTurnStatus(ZHANGSAN, usePrefTurn.turnId()); // 重读不增加计数
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.memory_usage_log WHERE turn_id = ?", Integer.class, usePrefTurn.turnId()))
                    .isEqualTo(usageCount1);

            // 3. M06 + M07：教学别名“青穗”-> P02，确认后新会话命中，工作台列表/删除后立即不可读
            ReceiptDto aliasTurn = coordinator.submitTurn(ZHANGSAN, "m2-alias-teach-0001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "记住青穗就是系统开发流程", null));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("PROPOSE", null, null, null, null, null, null, null, null, null, null, null,
                            new MutationDto("CREATE", "ALIAS", "青穗", "GLOBAL", "P02", "P02", null, "记住青穗就是系统开发流程"),
                            null, null, null, null, null, null),
                    List.of(), List.of(), 50, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            UUID aliasPropId = coordinator.getTurnStatus(ZHANGSAN, aliasTurn.turnId()).result().proposal().proposalId();
            ProposalDecisionReceiptDto aliasConfirmed = decisionService.decideProposal(
                    ZHANGSAN, aliasPropId, "m2-confirm-alias-0001", new ProposalDecisionRequestDto("CONFIRM", 0));

            TurnContext checkAliasCtx = new TurnContext(
                    TENANT, "zhangsan", "张三", ZHANGSAN.allowedDepts(), SHANGHAI, 1L, 1L,
                    UUID.randomUUID(), 0, UUID.randomUUID(), "NORMAL", "AUTO", "帮我看看青穗工单",
                    new PageDto(null, null, null, null, null), List.of("memory.alias.read", "tickets.list"), Clock.systemUTC()
            );
            RecallSnapshot aliasSnap = engine.prepare(checkAliasCtx, "", List.of(), WorkingStateV2.empty());
            assertThat(aliasSnap.sourcesForModel()).anyMatch(s -> "ALIAS".equals(s.kind()) && s.content().contains("青穗"));

            // 先归档别名来源会话并验证跨会话归档能检索到“青穗”，再删除“青穗”确认归档同步失效且支持同值重设（M07）
            archiveService.startArchive(ZHANGSAN, aliasTurn.sessionId(), "m2-alias-arch-key-0001", new ArchiveRequestDto(1));
            summaryClientRef.set(req -> new SummaryResponseDto(
                    req.requestRef(), req.targetSeq(),
                    "教学别名会话摘要：青穗 对应 P02 系统开发流程。", req.messages().stream().map(HistoryMessageDto::seq).toList(),
                    List.of()
            ));
            assertThat(summaryWorker.processNextJob()).isTrue();
            assertThat(memReader.searchReadyArchives(TENANT, "zhangsan", List.of("青穗"))).hasSize(1);

            UserContextHolder.set(ZHANGSAN);
            mockMvc.perform(get("/api/v2/memories"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.memories.length()").value(2));
            mockMvc.perform(delete("/api/v2/memories/" + aliasConfirmed.memoryId() + "?expectedVersion=1"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.deleted").value(true));
            mockMvc.perform(get("/api/v2/memories"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.memories.length()").value(1));
            RecallSnapshot afterDeleteSnap = engine.prepare(checkAliasCtx, "", List.of(), WorkingStateV2.empty());
            assertThat(afterDeleteSnap.sourcesForModel()).noneMatch(s -> "ALIAS".equals(s.kind()));
            // M07：删除后旧归档不再召回、旧版本与提案正文已清除，且允许用户同值重新提案并确认生效为 v2
            assertThat(memReader.searchReadyArchives(TENANT, "zhangsan", List.of("青穗"))).isEmpty();
            assertThat(jdbc.queryForObject("SELECT typed_value FROM memory_v2.memory_version WHERE item_id = ? AND version = 1", String.class, aliasConfirmed.memoryId()))
                    .isEmpty();
            assertThat(jdbc.queryForObject("SELECT new_value FROM memory_v2.proposal WHERE id = ?", String.class, aliasPropId))
                    .isNull();
            var reTeachSlot = memReader.findSlotForProposal(TENANT, "zhangsan", "ALIAS", "GLOBAL", "GLOBAL", "青穗");
            var reTeachCheck = intentGuard.evaluateMutation("NORMAL",
                    new MutationDto("CREATE", "ALIAS", "青穗", "GLOBAL", "P02", "P02", null, "记住青穗就是系统开发流程"),
                    "记住青穗就是系统开发流程", gateway.findFlows(TENANT, null, null), reTeachSlot);
            assertThat(reTeachCheck.accepted()).isTrue();
            assertThat(reTeachCheck.draft().expectedMemoryVersion()).isEqualTo(1);

            // 3b. 事务 C 有效性校验：原始用户消息删除后不得确认提案
            ReceiptDto deletedSrcTurn = coordinator.submitTurn(ZHANGSAN, "m2-src-del-prop-0001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "以后默认每次看8条", null));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("PROPOSE", null, null, null, null, null, null, null, null, null, null, null,
                            new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "8", null, null, "以后默认每次看8条"),
                            null, null, null, null, null, null),
                    List.of(), List.of(), 60, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            UUID deletedSrcPropId = coordinator.getTurnStatus(ZHANGSAN, deletedSrcTurn.turnId()).result().proposal().proposalId();
            jdbc.update("UPDATE memory_v2.message SET deleted_at = CURRENT_TIMESTAMP WHERE turn_id = ? AND role = 'user'", deletedSrcTurn.turnId());
            assertThatThrownBy(() -> decisionService.decideProposal(
                    ZHANGSAN, deletedSrcPropId, "m2-confirm-src-del-0001", new ProposalDecisionRequestDto("CONFIRM", 1)))
                    .isInstanceOf(V2ApiException.class)
                    .satisfies(e -> assertThat(((V2ApiException) e).getCode()).isEqualTo("SOURCE_INVALIDATED"));

            // 4. M08 + M09 + M10 + M02：空会话拒归档、NORMAL/READ_ONLY 交替、滚动摘要、重开失效与重试成功并可跨会话召回
            UUID emptySessId = propTurnA.sessionId();
            // propTurnA 已有 2 条消息；造一个真正 last_seq=0 的会话验证空会话拒绝归档
            UUID zeroMsgSess = UUID.randomUUID();
            jdbc.update("INSERT INTO memory_v2.session (id, tenant_id, user_id, title, version, last_seq, covered_seq, archive_state, archive_epoch) VALUES (?, ?, ?, '空会话', 0, 0, 0, 'ACTIVE', 0)",
                    zeroMsgSess, TENANT, "zhangsan");
            UserContextHolder.set(ZHANGSAN);
            mockMvc.perform(post("/api/v2/sessions/" + zeroMsgSess + "/archive")
                            .header("Idempotency-Key", "m2-empty-archive-key-0001")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedSessionVersion\":0}"))
                    .andExpect(status().is(422))
                    .andExpect(jsonPath("$.code").value("EMPTY_SESSION"));

            // M10：NORMAL -> READ_ONLY 交替，验证 READ_ONLY 消息在摘要与归档中均被放入 excludedSeqs
            ReceiptDto n1 = coordinator.submitTurn(ZHANGSAN, "m2-arch-n1-00001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "查询正常流程工单", new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            plannerRef.set(req -> queryP02Step(req, "FILTER_SET", 2, "前2条", null));
            assertThat(worker.processNextTurn()).isTrue();

            ReceiptDto r1 = coordinator.submitTurn(ZHANGSAN, "m2-arch-r1-00002",
                    new TurnRequestDto(n1.sessionId(), 1, "READ_ONLY", "AUTO", "这段临时敏感提问不要归档", null));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("NOTICE", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "SOCIAL"),
                    List.of(), List.of(), 30, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();

            List<SummaryRequestDto> capturedSummaryReqs = new ArrayList<>();
            summaryClientRef.set(req -> {
                capturedSummaryReqs.add(req);
                return new SummaryResponseDto(
                        req.requestRef(), req.targetSeq(),
                        "滚动或归档摘要：涉及P02审批与处理。", req.messages().stream().map(HistoryMessageDto::seq).toList(),
                        List.of("跟进P02")
                );
            });
            // 此时 last_seq = 4, trigger = 4 -> 已有 ROLLING_SUMMARY 任务入队
            assertThat(summaryWorker.processNextJob()).isTrue();
            assertThat(capturedSummaryReqs).hasSize(1);
            SummaryRequestDto rollingReq = capturedSummaryReqs.getFirst();
            assertThat(rollingReq.kind()).isEqualTo("ROLLING");
            assertThat(rollingReq.excludedSeqs()).containsExactly(3, 4); // READ_ONLY seq 3,4 不进入摘要正文
            assertThat(rollingReq.messages()).extracting(HistoryMessageDto::seq).containsExactly(1, 2);
            assertThat(jdbc.queryForObject("SELECT covered_seq FROM memory_v2.session WHERE id = ?", Integer.class, n1.sessionId()))
                    .isEqualTo(4);

            // M09：发起归档 epoch=1，期间插入新轮次重开会话，旧任务不得发布
            ArchiveReceiptDto arch1 = archiveService.startArchive(
                    ZHANGSAN, n1.sessionId(), "m2-arch-start-key-0001", new ArchiveRequestDto(2));
            assertThat(arch1.archiveEpoch()).isEqualTo(1);

            ReceiptDto reopenTurn = coordinator.submitTurn(ZHANGSAN, "m2-arch-reopen-0003",
                    new TurnRequestDto(n1.sessionId(), 2, "NORMAL", "AUTO", "重开后再问一句", null));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("NOTICE", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "SOCIAL"),
                    List.of(), List.of(), 30, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(reopenTurn.sessionId()).isEqualTo(n1.sessionId());
            // 旧 epoch=1 归档任务必须被取消且不能把 archive_state 设为 READY
            summaryWorker.processNextJob();
            assertThat(jdbc.queryForObject("SELECT archive_state FROM memory_v2.session WHERE id = ?", String.class, n1.sessionId()))
                    .isEqualTo("ACTIVE");

            // 再次归档 epoch=2 并注入失败 -> ERROR 可见
            archiveService.startArchive(ZHANGSAN, n1.sessionId(), "m2-arch-start-key-0002", new ArchiveRequestDto(3));
            summaryClientRef.set(req -> {
                throw new StepPlannerClient.StepCallException("MODEL_TIMEOUT", "摘要超时", true, null);
            });
            assertThat(summaryWorker.processNextJob()).isTrue();
            UserContextHolder.set(ZHANGSAN);
            mockMvc.perform(get("/api/v2/sessions/" + n1.sessionId() + "/archive"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("ERROR"))
                    .andExpect(jsonPath("$.error.code").value("MODEL_TIMEOUT"));

            // 重试归档 epoch=3 -> READY，并在新会话跨会话检索召回
            archiveService.startArchive(ZHANGSAN, n1.sessionId(), "m2-arch-start-key-0003", new ArchiveRequestDto(3));
            summaryClientRef.set(req -> {
                capturedSummaryReqs.add(req);
                return new SummaryResponseDto(
                        req.requestRef(), req.targetSeq(),
                        "完整归档摘要：P02审批共10条待跟进。", req.messages().stream().map(HistoryMessageDto::seq).toList(),
                        List.of()
                );
            });
            assertThat(summaryWorker.processNextJob()).isTrue();
            mockMvc.perform(get("/api/v2/sessions/" + n1.sessionId() + "/archive"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("READY"))
                    .andExpect(jsonPath("$.archiveEpoch").value(3));

            List<MemoryReader.ArchiveSummaryHit> hits = memReader.searchReadyArchives(TENANT, "zhangsan", List.of("P02审批"));
            assertThat(hits).hasSize(1);
            assertThat(hits.getFirst().summaryText()).contains("P02审批");
            assertThat(hits.getFirst().summaryText()).doesNotContain("临时敏感提问");

            // 5. M09 重开后归档状态不再误报 ARCHIVING
            ReceiptDto reopenReady = coordinator.submitTurn(ZHANGSAN, "m2-reopen-ready-0004",
                    new TurnRequestDto(n1.sessionId(), 3, "NORMAL", "AUTO", "再继续问一句", null));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("NOTICE", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "SOCIAL"),
                    List.of(), List.of(), 30, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(reopenReady.sessionId()).isEqualTo(n1.sessionId());
            UserContextHolder.set(ZHANGSAN);
            mockMvc.perform(get("/api/v2/sessions/" + n1.sessionId() + "/archive"))
                    .andExpect(status().isNotFound());

            // 6. M10 READ_ONLY 不写入 memory_usage_log，且全只读会话拒绝归档（NO_ARCHIVABLE_CONTENT）
            ReceiptDto roOnlyTurn = coordinator.submitTurn(ZHANGSAN, "m2-ro-nousage-00001",
                    new TurnRequestDto(null, 0, "READ_ONLY", "AUTO", "看下P02未办结工单",
                            new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            plannerRef.set(req -> new StepResponseDto(req.requestRef(),
                    new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                            new PageDto("P02", null, "CREATED_AT", "ALL", null),
                            "OPEN", null, "FILTER_SET", null, null, "LIST",
                            new QueryBasisDto(
                                    new QueryOriginDto("USER", "看下", null),
                                    new QueryOriginDto("USER", "工单", null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null,
                                    new QueryOriginDto("PAGE", null, null),
                                    new QueryOriginDto("PAGE", null, null),
                                    null,
                                    new QueryOriginDto("USER", "未办结", null),
                                    null
                            ),
                            null, null, null, null),
                    List.of("p1"), List.of(), 70, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.memory_usage_log WHERE turn_id = ?", Integer.class, roOnlyTurn.turnId()))
                    .isZero();
            UserContextHolder.set(ZHANGSAN);
            mockMvc.perform(post("/api/v2/sessions/" + roOnlyTurn.sessionId() + "/archive")
                            .header("Idempotency-Key", "m2-ro-empty-arch-0001")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedSessionVersion\":1}"))
                    .andExpect(status().is(422))
                    .andExpect(jsonPath("$.code").value("NO_ARCHIVABLE_CONTENT"));

            // 7. M02 滚动摘要首次超时后自动回到 PENDING 并恢复推进
            ReceiptDto retryRoll1 = coordinator.submitTurn(ZHANGSAN, "m2-roll-retry-00001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "第1轮普通查询", new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            plannerRef.set(req -> queryP02Step(req, "FILTER_SET", 2, "前2条", null));
            assertThat(worker.processNextTurn()).isTrue();
            ReceiptDto retryRoll2 = coordinator.submitTurn(ZHANGSAN, "m2-roll-retry-00002",
                    new TurnRequestDto(retryRoll1.sessionId(), 1, "NORMAL", "AUTO", "第2轮普通查询", new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(retryRoll2.sessionId()).isEqualTo(retryRoll1.sessionId());
            summaryClientRef.set(req -> {
                throw new StepPlannerClient.StepCallException("MODEL_TIMEOUT", "首轮摘要短暂超时", true, null);
            });
            assertThat(summaryWorker.processNextJob()).isTrue();
            assertThat(jdbc.queryForObject("SELECT covered_seq FROM memory_v2.session WHERE id = ?", Integer.class, retryRoll1.sessionId()))
                    .isZero();
            summaryClientRef.set(req -> new SummaryResponseDto(
                    req.requestRef(), req.targetSeq(),
                    "恢复后滚动摘要。", req.messages().stream().map(HistoryMessageDto::seq).toList(),
                    List.of()
            ));
            assertThat(summaryWorker.processNextJob()).isTrue();
            assertThat(jdbc.queryForObject("SELECT covered_seq FROM memory_v2.session WHERE id = ?", Integer.class, retryRoll1.sessionId()))
                    .isEqualTo(4);

            // 8. M08 超长会话（52 轮 = 104 条消息）分批归档至 READY
            while (summaryWorker.processNextJob()) {} // 清空前序测试入队的滚动摘要任务
            UUID longSessId = UUID.randomUUID();
            jdbc.update("INSERT INTO memory_v2.session (id, tenant_id, user_id, title, version, last_seq, covered_seq, archive_state, archive_epoch) VALUES (?, ?, ?, '长会话', 52, 104, 0, 'ACTIVE', 0)",
                    longSessId, TENANT, "zhangsan");
            for (int t = 0; t < 52; t++) {
                UUID tid = UUID.randomUUID();
                jdbc.update("INSERT INTO memory_v2.turn (id, session_id, tenant_id, user_id, operation, request_key, body_hash, expected_version, mode, intent, state, attempt, deadline) VALUES (?, ?, ?, ?, 'TURN_SUBMIT', ?, 'h', ?, 'NORMAL', 'AUTO', 'COMPLETED', 1, CURRENT_TIMESTAMP + interval '1 minute')",
                        tid, longSessId, TENANT, "zhangsan", "long-turn-" + t + "-" + tid, t);
                jdbc.update("INSERT INTO memory_v2.message (id, session_id, tenant_id, user_id, seq, turn_id, role, content_cipher, excluded_from_archive) VALUES (?, ?, ?, ?, ?, ?, 'user', ?, FALSE)",
                        UUID.randomUUID(), longSessId, TENANT, "zhangsan", t * 2 + 1, tid, cipher.encrypt("用户第" + (t + 1) + "轮提问"));
                jdbc.update("INSERT INTO memory_v2.message (id, session_id, tenant_id, user_id, seq, turn_id, role, content_cipher, excluded_from_archive) VALUES (?, ?, ?, ?, ?, ?, 'assistant', ?, FALSE)",
                        UUID.randomUUID(), longSessId, TENANT, "zhangsan", t * 2 + 2, tid, cipher.encrypt("助手第" + (t + 1) + "轮回答"));
            }
            List<SummaryRequestDto> longBatchReqs = new ArrayList<>();
            summaryClientRef.set(req -> {
                longBatchReqs.add(req);
                assertThat(req.messages().size()).isLessThanOrEqualTo(100);
                return new SummaryResponseDto(
                        req.requestRef(), req.targetSeq(),
                        "长会话批次摘要至seq=" + req.targetSeq(),
                        req.messages().stream().map(HistoryMessageDto::seq).toList(),
                        List.of()
                );
            });
            archiveService.startArchive(ZHANGSAN, longSessId, "m2-long-arch-key-0001", new ArchiveRequestDto(52));
            assertThat(summaryWorker.processNextJob()).isTrue();
            assertThat(longBatchReqs).hasSize(2);
            assertThat(longBatchReqs.get(0).targetSeq()).isEqualTo(90);
            assertThat(longBatchReqs.get(1).previousThrough()).isEqualTo(90);
            assertThat(longBatchReqs.get(1).previousSummary()).contains("seq=90");
            assertThat(longBatchReqs.get(1).targetSeq()).isEqualTo(104);
            assertThat(jdbc.queryForObject("SELECT archive_state FROM memory_v2.session WHERE id = ?", String.class, longSessId))
                    .isEqualTo("READY");
        } finally {
            dropDatabaseQuietly(dbName);
        }
    }

    private static StepResponseDto queryP02Step(StepRequestDto stepReq, String scope, Integer limit, String limitExcerpt, List<String> ticketIds) {
        QueryBasisDto basis = new QueryBasisDto(
                new QueryOriginDto("USER", stepReq.message().substring(0, Math.min(2, stepReq.message().length())), null),
                new QueryOriginDto("USER", stepReq.message().substring(0, Math.min(2, stepReq.message().length())), null),
                new QueryOriginDto("PAGE", null, null),
                null,
                new QueryOriginDto("PAGE", null, null),
                new QueryOriginDto("PAGE", null, null),
                null, null,
                limit != null ? new QueryOriginDto("USER", limitExcerpt, null) : null
        );
        return new StepResponseDto(
                stepReq.requestRef(),
                new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                        new PageDto("P02", null, "CREATED_AT", "ALL", ticketIds),
                        "OPEN", limit, scope, null, null, "LIST", basis, null, null, null, null),
                List.of(), List.of(), 100, "MEASURED", "v2"
        );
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
