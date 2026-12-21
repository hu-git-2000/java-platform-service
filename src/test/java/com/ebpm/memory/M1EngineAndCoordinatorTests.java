package com.ebpm.memory;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.config.UserContextFilter;
import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.controller.DemoTicketController;
import com.ebpm.memory.controller.InternalAgentController;
import com.ebpm.memory.controller.PortalChatController;
import com.ebpm.memory.controller.PortalMemoryController;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.security.BearerTokenVerifier;
import com.ebpm.memory.security.CipherService;
import com.ebpm.memory.service.DemoTicketService;
import com.ebpm.memory.v2.controller.V2ExceptionHandler;
import com.ebpm.memory.v2.controller.V2SessionController;
import com.ebpm.memory.v2.controller.V2TurnController;
import com.ebpm.memory.v2.engine.FocusReducer;
import com.ebpm.memory.v2.engine.IntentGuard;
import com.ebpm.memory.v2.engine.MemoryEngine;
import com.ebpm.memory.v2.engine.MemoryEngineModels.*;
import com.ebpm.memory.v2.engine.MemoryKeyNormalizer;
import com.ebpm.memory.v2.engine.MemoryReader;
import com.ebpm.memory.v2.engine.MemoryResolver;
import com.ebpm.memory.v2.engine.ResultRenderer;
import com.ebpm.memory.v2.gateway.BusinessTicketGateway;
import com.ebpm.memory.v2.gateway.DemoTicketGateway;
import com.ebpm.memory.v2.gateway.TicketGateway.FlowCatalogEntry;
import com.ebpm.memory.v2.gateway.TicketGateway.QueryOutcome;
import com.ebpm.memory.v2.gateway.TicketGateway.TicketQueryCriteria;
import com.ebpm.memory.v2.gateway.TicketGateway.TicketQueryResult;
import com.ebpm.memory.v2.model.V2Dtos.*;
import com.ebpm.memory.v2.service.CapabilityRegistry;
import com.ebpm.memory.v2.service.CapabilityRegistry.CapabilityPolicy;
import com.ebpm.memory.v2.service.CommitService;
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
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M1 核心单元测试与 PostgreSQL memory_v2 真实数据库集成测试：
 * - IntentGuard / MemoryResolver / FocusReducer 纯领域规则校验；
 * - V2SchemaMigrationService 空库建表与 PROD/DEMO 隔离及 V1 入口下线；
 * - DemoTicketGateway 时区边界（CURRENT_MONTH/QUARTER）、COUNT、EMPTY 与权限隔离；
 * - TurnCoordinator / TurnWorker / CommitService 并发幂等（C04）、版本忙碌锁（C05）、
 *   租约接管（C06）、读时权限重验（C09）、取消提交竞态（C10）、PRIVATE 无留存（M11/M12）及两轮 SCOPE 澄清闭环。
 */
class M1EngineAndCoordinatorTests {

    private static final String TENANT = "ebpm_corp";
    private static final UserContext ZHANGSAN = new UserContext(TENANT, "zhangsan", "张三", List.of("研发部", "架构组"));
    private static final UserContext LISI = new UserContext(TENANT, "lisi", "李四", List.of("采购部"));
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final IntentGuard intentGuard = new IntentGuard();
    private final MemoryResolver memoryResolver = new MemoryResolver(intentGuard);
    private final FocusReducer focusReducer = new FocusReducer();

    @AfterEach
    void cleanupHolder() {
        UserContextHolder.clear();
    }

    // -------------------------------------------------------------------------
    // 1. 纯单元引擎测试：IntentGuard / MemoryResolver / FocusReducer
    // -------------------------------------------------------------------------

    @Test
    void intentGuardLimitPrecedenceAndNegationProtection() {
        MemoryRecord flowPref = prefRecord("FLOW", "P02", "4", 2);
        MemoryRecord globalPref = prefRecord("GLOBAL", "GLOBAL", "7", 1);

        var countDecision = intentGuard.resolveLimit("COUNT", 5, "5条", "统计这5条一共几个", flowPref, globalPref);
        assertThat(countDecision.valid()).isFalse();

        var countValid = intentGuard.resolveLimit("COUNT", null, null, "一共几个未办结工单？", flowPref, globalPref);
        assertThat(countValid.valid()).isTrue();
        assertThat(countValid.limit()).isNull();

        var explicit = intentGuard.resolveLimit("LIST", 3, "看3条", "这次只看3条工单", flowPref, globalPref);
        assertThat(explicit.valid()).isTrue();
        assertThat(explicit.limit()).isEqualTo(3);

        var flowApplied = intentGuard.resolveLimit("LIST", null, null, "查看未办结工单", flowPref, globalPref);
        assertThat(flowApplied.valid()).isTrue();
        assertThat(flowApplied.limit()).isEqualTo(4);
        assertThat(flowApplied.appliedRecord()).isEqualTo(flowPref);

        var globalApplied = intentGuard.resolveLimit("LIST", null, null, "查看未办结工单", null, globalPref);
        assertThat(globalApplied.valid()).isTrue();
        assertThat(globalApplied.limit()).isEqualTo(7);

        var defaultLimit = intentGuard.resolveLimit("LIST", null, null, "查看未办结工单", null, null);
        assertThat(defaultLimit.valid()).isTrue();
        assertThat(defaultLimit.limit()).isEqualTo(20);

        assertThat(intentGuard.resolveLimit("LIST", 0, "0条", "查看0条", null, null).valid()).isFalse();
        assertThat(intentGuard.resolveLimit("LIST", 51, "51条", "查看51条", null, null).valid()).isFalse();
        assertThat(intentGuard.resolveLimit("LIST", 3, "5条", "查看5条", null, null).valid()).isFalse();
        assertThat(intentGuard.resolveLimit("LIST", 3, "看3条", "为什么总是看3条？", null, null).valid()).isFalse();
    }

    @Test
    void intentGuardMutationSuppressionAndValidation() {
        List<FlowCatalogEntry> flows = List.of(
                new FlowCatalogEntry("P02", "架构评审", List.of("技术评审", "安全审批"), "7d", "v1", 300, Set.of("CREATED_AT"))
        );

        var validPref = new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "6", null, null, "以后默认每次看6条");
        assertThat(intentGuard.evaluateMutation("READ_ONLY", validPref, "以后默认每次看6条", flows, null).suppressed()).isTrue();
        assertThat(intentGuard.evaluateMutation("PRIVATE", validPref, "以后默认每次看6条", flows, null).suppressed()).isTrue();

        var missingVal = new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", null, null, null, "帮我设置一下");
        var missingRes = intentGuard.evaluateMutation("NORMAL", missingVal, "帮我设置一下", flows, null);
        assertThat(missingRes.suppressed()).isTrue();
        assertThat(missingRes.clarifyMissing()).isEqualTo("MEMORY_VALUE");

        var negated = new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "8", null, null, "默认8条");
        assertThat(intentGuard.evaluateMutation("NORMAL", negated, "不是说以后默认8条，我就问问", flows, null).suppressed()).isTrue();

        var quoted = new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "5", null, null, "默认5条");
        assertThat(intentGuard.evaluateMutation("NORMAL", quoted, "同事消息里写着「默认5条」，先别照那个改", flows, null).suppressed()).isTrue();

        var question = new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "5", null, null, "默认5条？");
        assertThat(intentGuard.evaluateMutation("NORMAL", question, "我现在是默认5条？", flows, null).suppressed()).isTrue();

        var existingGlobal5 = prefRecord("GLOBAL", "GLOBAL", "5", 3);
        var duplicate = new MutationDto("REPLACE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "5", null, null, "默认看5条");
        assertThat(intentGuard.evaluateMutation("NORMAL", duplicate, "以后还是默认看5条吧", flows, existingGlobal5).alreadyEffective()).isTrue();

        var badAlias = new MutationDto("CREATE", "ALIAS", "高优审批", "GLOBAL", "P99", "P99", null, "高优审批指P99");
        assertThat(intentGuard.evaluateMutation("NORMAL", badAlias, "高优审批指P99", flows, null).suppressed()).isTrue();

        var acceptedAlias = new MutationDto("CREATE", "ALIAS", "架评", "GLOBAL", "P02", "P02", "技术评审", "架评指的是架构评审技术评审");
        var aliasRes = intentGuard.evaluateMutation("NORMAL", acceptedAlias, "记住架评指的是架构评审技术评审", flows, null);
        assertThat(aliasRes.accepted()).isTrue();
        assertThat(aliasRes.draft().operation()).isEqualTo("CREATE");
        assertThat(aliasRes.draft().targetFlowId()).isEqualTo("P02");

        // N03/N08：中文数字精确边界与单次展示“这次只看3条”抑制
        assertThat(MemoryKeyNormalizer.excerptMatchesNumber("列出前十二条", 2)).isFalse();
        assertThat(MemoryKeyNormalizer.excerptMatchesNumber("列出前十二条", 12)).isTrue();
        assertThat(MemoryKeyNormalizer.excerptMatchesNumber("查看二十条", 2)).isFalse();
        assertThat(MemoryKeyNormalizer.excerptMatchesNumber("看两条工单", 2)).isTrue();

        var oneOffPref = new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "3", null, null, "这次只看3条");
        assertThat(intentGuard.evaluateMutation("NORMAL", oneOffPref, "这次只看3条", flows, null).suppressed()).isTrue();
    }

    @Test
    void memoryResolverBlocksPageMismatchUseSourceMismatchAndCapabilityViolation() {
        FlowCatalogEntry p02 = new FlowCatalogEntry("P02", "架构评审", List.of("技术评审"), "7d", "v1", 300, Set.of("CREATED_AT"));
        FlowCatalogEntry p05 = new FlowCatalogEntry("P05", "采购审批", List.of("资质审核"), "7d", "v1", 300, Set.of("CREATED_AT"));
        TurnContext ctxOnP05 = sampleContext(
                "NORMAL", "AUTO", "统计当前流程未办结数量",
                new PageDto("P05", null, "CREATED_AT", "ALL", null),
                List.of("tickets.count", "flow.read")
        );
        RecallSnapshot snap = new RecallSnapshot("", List.of(), WorkingStateV2.empty(), null, null, null, null);
        snap.registerSource(new AuthorizedSource("f1", "FLOW", 1, "P05 规则", null, p05), true);

        // 页面选 P05，模型篡改查询 P02 并标 from=PAGE 必须被拒绝
        ActionDto wrongPageAction = new ActionDto(
                "QUERY_TICKETS", null, null, null, null, null, null,
                new PageDto("P02", null, "CREATED_AT", "ALL", null),
                null, null, "FILTER_SET", null, null, "COUNT",
                new QueryBasisDto(
                        new QueryOriginDto("USER", "数量", null),
                        new QueryOriginDto("USER", "未办结", null),
                        new QueryOriginDto("PAGE", null, null),
                        null,
                        new QueryOriginDto("PAGE", null, null),
                        new QueryOriginDto("PAGE", null, null),
                        null, null, null
                ),
                null, null, null, null
        );
        Resolution hijackBlocked = memoryResolver.resolve(
                ctxOnP05, snap,
                new StepResponseDto(UUID.randomUUID(), wrongPageAction, List.of("f1"), List.of(), 90, "MEASURED", "v2"),
                List.of(p02, p05), null, 3,
                Map.of("tickets.count", new CapabilityPolicy("tickets.count", "DEMO", Set.of("flowId", "dateField", "period"), Set.of("COUNT"), 300))
        );
        assertThat(hijackBlocked).isInstanceOf(Clarify.class);

        // USE_SOURCE 将 FLOW 引用与 PREFERENCE 字段混用必须拒绝（不得 VERIFIED）
        ActionDto wrongUseSource = new ActionDto(
                "USE_SOURCE", null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, "f1", "PREFERENCE", null, null
        );
        Resolution useSourceBlocked = memoryResolver.resolve(
                ctxOnP05, snap,
                new StepResponseDto(UUID.randomUUID(), wrongUseSource, List.of("f1"), List.of(), 60, "MEASURED", "v2"),
                List.of(p02, p05), null, 3,
                Map.of("flow.read", new CapabilityPolicy("flow.read", "DEMO", Set.of("flowId"), Set.of("FLOW_RULE", "FLOW_STAGES"), 3600))
        );
        assertThat(useSourceBlocked).isInstanceOf(Notice.class);
        assertThat(((Notice) useSourceBlocked).verdict()).isEqualTo("UNSUPPORTED");

        // 能力表禁止该字段时拒绝 QUERY_TICKETS
        ActionDto disallowedField = new ActionDto(
                "QUERY_TICKETS", null, null, null, null, null, null,
                new PageDto("P05", null, "CREATED_AT", "ALL", null),
                null, null, "FILTER_SET", null, null, "COUNT",
                new QueryBasisDto(
                        new QueryOriginDto("USER", "数量", null),
                        new QueryOriginDto("USER", "未办结", null),
                        new QueryOriginDto("PAGE", null, null),
                        null,
                        new QueryOriginDto("PAGE", null, null),
                        new QueryOriginDto("PAGE", null, null),
                        null, null, null
                ),
                null, null, null, null
        );
        Resolution policyBlocked = memoryResolver.resolve(
                ctxOnP05, snap,
                new StepResponseDto(UUID.randomUUID(), disallowedField, List.of("f1"), List.of(), 80, "MEASURED", "v2"),
                List.of(p02, p05), null, 3,
                Map.of("tickets.count", new CapabilityPolicy("tickets.count", "DEMO", Set.of("flowId"), Set.of("COUNT"), 300))
        );
        assertThat(policyBlocked).isInstanceOf(Notice.class);
        assertThat(((Notice) policyBlocked).verdict()).isEqualTo("UNSUPPORTED");
    }

    @Test
    void memoryResolverValidatesAliasConsistencyBudgetTrimmedPrefsAndClarifyFlow() {
        FlowCatalogEntry p02 = new FlowCatalogEntry("P02", "架构评审", List.of("技术评审"), "7d", "v1", 300, Set.of("CREATED_AT", "DUE_AT"));
        TurnContext ctx = sampleContext("NORMAL", "AUTO", "帮我看看这批架评单子", new PageDto(null, null, "CREATED_AT", "ALL", null), List.of("tickets.list", "memory.alias.read"));

        MemoryRecord aliasRec = new MemoryRecord(
                UUID.randomUUID(), 2, "ALIAS", "GLOBAL", "GLOBAL", "架评", "架评", "P02", "P02", null, null, null
        );
        MemoryRecord globalPref = prefRecord("GLOBAL", "GLOBAL", "7", 1);

        // 模拟 Push/上下文窗口将 globalPref 从 sentRefs 中裁剪掉，但 snapshot 仍保底提供有效限额（N04）
        RecallSnapshot snap = new RecallSnapshot("", List.of(), WorkingStateV2.empty(), null, null, 7, globalPref);
        snap.registerSource(new AuthorizedSource("a1", "ALIAS", 2, "架评->P02", aliasRec, null), true);

        // 1. aliasRef 与 basis.flowId.ref 不一致时强制拒绝并进入流程澄清
        ActionDto mismatchedAliasAction = new ActionDto(
                "QUERY_TICKETS", null, null, null, null, null, null,
                new PageDto("P02", null, "CREATED_AT", "ALL", null),
                "OPEN", null, "FILTER_SET", "a999", null, "LIST",
                new QueryBasisDto(
                        new QueryOriginDto("USER", "单子", null),
                        new QueryOriginDto("USER", "架评单子", null),
                        new QueryOriginDto("REF", null, "a1"),
                        null,
                        new QueryOriginDto("PAGE", null, null),
                        new QueryOriginDto("PAGE", null, null),
                        null,
                        new QueryOriginDto("USER", "单子", null),
                        null
                ),
                null, null, null, null
        );
        StepResponseDto badResp = new StepResponseDto(UUID.randomUUID(), mismatchedAliasAction, List.of("a1"), List.of(), 100, "MEASURED", "v2");
        Resolution badRes = memoryResolver.resolve(ctx, snap, badResp, List.of(p02), null, 3);
        assertThat(badRes).isInstanceOf(Clarify.class);
        assertThat(((Clarify) badRes).missing()).isEqualTo("FLOW");

        // 2. 正确的 aliasRef + 未在 sentRefs 里的被裁剪全局偏好仍旧生效 limit=7
        ActionDto validAliasAction = new ActionDto(
                "QUERY_TICKETS", null, null, null, null, null, null,
                new PageDto("P02", null, "CREATED_AT", "ALL", null),
                "OPEN", null, "FILTER_SET", "a1", null, "LIST",
                mismatchedAliasAction.basis(), null, null, null, null
        );
        StepResponseDto okResp = new StepResponseDto(UUID.randomUUID(), validAliasAction, List.of("a1"), List.of("p_trimmed"), 100, "MEASURED", "v2");
        Resolution okRes = memoryResolver.resolve(ctx, snap, okResp, List.of(p02), null, 3);
        assertThat(okRes).isInstanceOf(ExecuteQuery.class);
        ExecuteQuery eq = (ExecuteQuery) okRes;
        assertThat(eq.effectiveLimit()).isEqualTo(7);
        assertThat(eq.criteria().flowId()).isEqualTo("P02");
        assertThat(eq.citedMemories()).anyMatch(u -> u.itemId().equals(aliasRec.itemId()) && "CITED".equals(u.usageKind()));
        assertThat(eq.appliedMemories()).anyMatch(u -> u.itemId().equals(globalPref.itemId()) && "APPLIED".equals(u.usageKind()));

        // 3. NOTICE(NO_RECORD) 且尚未按需检索 ALIAS 时，自动转换为 LOOKUP_MEMORY 保障无触发词召回
        ActionDto noticeNoRecord = new ActionDto(
                "NOTICE", null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, "NO_RECORD"
        );
        Resolution autoLookup = memoryResolver.resolve(ctx, snap,
                new StepResponseDto(UUID.randomUUID(), noticeNoRecord, List.of(), List.of(), 50, "MEASURED", "v2"),
                List.of(p02), null, 2);
        assertThat(autoLookup).isInstanceOf(ContinueLookup.class);
        assertThat(((ContinueLookup) autoLookup).lookupKind()).isEqualTo("ALIAS");
    }

    @Test
    void memoryEngineAndResolverRejectDisabledCapabilitiesAndEmptyPolicies() {
        FlowCatalogEntry p02 = new FlowCatalogEntry("P02", "架构评审", List.of("技术评审"), "7d", "v1", 300, Set.of("CREATED_AT"));
        MemoryRecord pref = prefRecord("GLOBAL", "GLOBAL", "5", 2);
        MemoryRecord alias = new MemoryRecord(
                UUID.randomUUID(), 1, "ALIAS", "GLOBAL", "GLOBAL", "架评", "架评", "P02", "P02", null, null, null
        );
        MemoryRecord exp = new MemoryRecord(
                UUID.randomUUID(), 1, "EXPERIENCE", "GLOBAL", "GLOBAL", "审批规则", "审批规则", "需双人复核", null, null, null, null
        );
        MemoryReader stubReader = new MemoryReader(null, null) {
            @Override
            public List<MemoryRecord> loadActivePreferences(String tenantId, String userId, String flowId) {
                return List.of(pref);
            }

            @Override
            public List<MemoryRecord> findMatchingAliasesInText(String tenantId, String userId, String message) {
                return List.of(alias);
            }

            @Override
            public List<MemoryRecord> lookupExactByKey(String tenantId, String userId, String type, String rawKey) {
                return "ALIAS".equals(type) ? List.of(alias) : List.of(pref);
            }

            @Override
            public List<MemoryRecord> searchExperiences(String tenantId, String userId, List<String> terms) {
                return List.of(exp);
            }

            @Override
            public List<ArchiveSummaryHit> searchReadyArchives(String tenantId, String userId, List<String> terms) {
                return List.of(new ArchiveSummaryHit(UUID.randomUUID(), "历史归档", 1, "已确认结论"));
            }
        };
        com.ebpm.memory.v2.gateway.TicketGateway stubGateway = new com.ebpm.memory.v2.gateway.TicketGateway() {
            @Override public boolean isAvailable() { return true; }
            @Override public String sourceType() { return "DEMO"; }
            @Override public TicketQueryResult query(TicketQueryCriteria criteria) {
                return new TicketQueryResult(QueryOutcome.EMPTY, "DEMO", "v1", OffsetDateTime.now(ZoneOffset.UTC), 0, List.of(), null, null);
            }
            @Override public List<FlowCatalogEntry> findFlows(String tenantId, String flowId, String nameQuery) {
                return List.of(p02);
            }
        };
        MemoryEngine engine = new MemoryEngine(
                stubReader, memoryResolver, focusReducer, new ResultRenderer(), stubGateway, null, new ObjectMapper(), null
        );

        TurnContext noCapNormal = sampleContext(
                "NORMAL", "AUTO", "看看架评默认审批规则与历史归档",
                new PageDto("P02", null, "CREATED_AT", "ALL", null), List.of()
        );
        RecallSnapshot normalSnap = engine.prepare(noCapNormal, "", List.of(), WorkingStateV2.empty());
        assertThat(normalSnap.sourcesForModel()).isEmpty();
        assertThat(normalSnap.allowedSourcesByRef()).isEmpty();
        assertThat(normalSnap.flowPreferenceRecord()).isNull();
        assertThat(normalSnap.globalPreferenceRecord()).isNull();
        assertThat(normalSnap.flowEffectiveLimit()).isNull();
        assertThat(normalSnap.globalEffectiveLimit()).isNull();
        assertThat(normalSnap.usageRefs()).isEmpty();

        TurnContext noCapPrivate = sampleContext(
                "PRIVATE", "AUTO", "看看P02规则",
                new PageDto("P02", null, "CREATED_AT", "ALL", null), List.of()
        );
        RecallSnapshot privateSnap = engine.prepare(noCapPrivate, "", List.of(), WorkingStateV2.empty());
        assertThat(privateSnap.sourcesForModel()).isEmpty();
        assertThat(privateSnap.allowedSourcesByRef()).isEmpty();

        assertThat(engine.lookup(noCapNormal, normalSnap, 0, new ContinueLookup("GET_FLOW", null, null, null, null, "P02", null)).match())
                .isEqualTo("EMPTY");
        for (String kind : List.of("PREFERENCE", "ALIAS", "EXPERIENCE", "ARCHIVE")) {
            ObservationDto obs = engine.lookup(noCapNormal, normalSnap, 1,
                    new ContinueLookup("LOOKUP_MEMORY", kind, "默认", "规则", null, null, null));
            assertThat(obs.items()).isEmpty();
            assertThat(obs.match()).isEqualTo("EMPTY");
        }
        assertThat(normalSnap.allowedSourcesByRef()).isEmpty();

        // Resolver：GET_FLOW / LOOKUP_MEMORY / USE_SOURCE（即使 policies 为空 Map.of()）在无能力时均须拒绝
        Resolution getFlowBlocked = memoryResolver.resolve(
                noCapNormal, normalSnap,
                new StepResponseDto(UUID.randomUUID(),
                        new ActionDto("GET_FLOW", null, null, null, null, "P02", null, null, null, null, null, null, null, null, null, null, null, null, null),
                        List.of(), List.of(), 50, "MEASURED", "v2"),
                List.of(p02), null, 3, Map.of()
        );
        assertThat(getFlowBlocked).isInstanceOf(Notice.class);
        assertThat(((Notice) getFlowBlocked).verdict()).isEqualTo("UNSUPPORTED");

        Resolution lookupBlocked = memoryResolver.resolve(
                noCapNormal, normalSnap,
                new StepResponseDto(UUID.randomUUID(),
                        new ActionDto("LOOKUP_MEMORY", "规则", "PREFERENCE", "规则", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null),
                        List.of(), List.of(), 50, "MEASURED", "v2"),
                List.of(p02), null, 3, Map.of()
        );
        assertThat(lookupBlocked).isInstanceOf(Notice.class);
        assertThat(((Notice) lookupBlocked).verdict()).isEqualTo("UNSUPPORTED");

        RecallSnapshot injectedSnap = new RecallSnapshot("", List.of(), WorkingStateV2.empty(), null, null, null, null);
        injectedSnap.registerSource(new AuthorizedSource("f1", "FLOW", 1, "P02 规则", null, p02), true);
        injectedSnap.registerSource(new AuthorizedSource("p1", "PREFERENCE", 2, "pref", pref, null), true);
        injectedSnap.registerSource(new AuthorizedSource("a1", "ALIAS", 1, "alias", alias, null), true);
        injectedSnap.registerSource(new AuthorizedSource("e1", "EXPERIENCE", 1, "exp", exp, null), true);
        injectedSnap.registerSource(new AuthorizedSource("h1", "ARCHIVE", 1, "archive", null, null), true);

        for (var entry : Map.of(
                "f1", "FLOW_RULE",
                "p1", "PREFERENCE",
                "a1", "ALIAS",
                "e1", "EXPERIENCE",
                "h1", "ARCHIVE"
        ).entrySet()) {
            Resolution useBlocked = memoryResolver.resolve(
                    noCapNormal, injectedSnap,
                    new StepResponseDto(UUID.randomUUID(),
                            new ActionDto("USE_SOURCE", null, null, null, null, null, null, null, null, null, null,
                                    null, null, null, null, entry.getKey(), entry.getValue(), null, null),
                            List.of(entry.getKey()), List.of(), 60, "MEASURED", "v2"),
                    List.of(p02), null, 3, Map.of()
            );
            assertThat(useBlocked).isInstanceOf(Notice.class);
            assertThat(((Notice) useBlocked).verdict()).isEqualTo("UNSUPPORTED");
        }
    }

    @Test
    void attachedMutationRequiresProposeCapability() {
        FlowCatalogEntry p02 = new FlowCatalogEntry("P02", "架构评审", List.of("技术评审"), "7d", "v1", 300, Set.of("CREATED_AT", "DUE_AT"));
        MemoryRecord aliasRec = new MemoryRecord(
                UUID.randomUUID(), 2, "ALIAS", "GLOBAL", "GLOBAL", "架评", "架评", "P02", "P02", null, null, null
        );
        RecallSnapshot snap = new RecallSnapshot("", List.of(), WorkingStateV2.empty(), null, null, null, null);
        snap.registerSource(new AuthorizedSource("a1", "ALIAS", 2, "架评->P02", aliasRec, null), true);

        String msg = "帮我看看这批架评单子，记住架评指的是架构评审技术评审";
        MutationDto mutation = new MutationDto("CREATE", "ALIAS", "架评", "GLOBAL", "P02", "P02", "技术评审", "架评指的是架构评审技术评审");
        QueryBasisDto basis = new QueryBasisDto(
                new QueryOriginDto("USER", "单子", null),
                new QueryOriginDto("USER", "架评单子", null),
                new QueryOriginDto("REF", null, "a1"),
                null,
                new QueryOriginDto("PAGE", null, null),
                new QueryOriginDto("PAGE", null, null),
                null,
                new QueryOriginDto("USER", "单子", null),
                null
        );
        ActionDto action = new ActionDto(
                "QUERY_TICKETS", null, null, null, null, null, null,
                new PageDto("P02", null, "CREATED_AT", "ALL", null),
                "OPEN", null, "FILTER_SET", "a1", mutation, "LIST", basis, null, null, null, null
        );
        StepResponseDto resp = new StepResponseDto(UUID.randomUUID(), action, List.of("a1"), List.of(), 100, "MEASURED", "v2");
        PageDto page = new PageDto(null, null, "CREATED_AT", "ALL", null);

        // 未开放 memory.propose：查询照常执行，附带变更被抑制且不生成草案
        Resolution blocked = memoryResolver.resolve(
                sampleContext("NORMAL", "AUTO", msg, page, List.of("tickets.list", "memory.alias.read")),
                snap, resp, List.of(p02), null, 3);
        assertThat(blocked).isInstanceOf(ExecuteQuery.class);
        assertThat(((ExecuteQuery) blocked).proposalDraft()).isNull();
        assertThat(((ExecuteQuery) blocked).suppressedMutationNote()).contains("提案能力");

        // 对照：开放 memory.propose 时同一动作生成待确认草案
        Resolution allowed = memoryResolver.resolve(
                sampleContext("NORMAL", "AUTO", msg, page, List.of("tickets.list", "memory.alias.read", "memory.propose")),
                snap, resp, List.of(p02), null, 3);
        assertThat(allowed).isInstanceOf(ExecuteQuery.class);
        assertThat(((ExecuteQuery) allowed).proposalDraft()).isNotNull();
    }

    @Test
    void focusReducerClearsStaleFocusOnEmptyAndPreservesOnUnavailable() {
        WorkingStateV2 prev = new WorkingStateV2(
                List.of("JG-001", "JG-002"),
                Map.of("flowId", "P02", "status", "OPEN"),
                "FILTER_SET",
                10,
                UUID.randomUUID(),
                "2026-12-20T00:00:00Z",
                "demo-v1",
                new PendingStateV2("SCOPE", "请选择范围", "P02", null, "CREATED_AT", "ALL", "OPEN", "LIST", null, List.of("JG-001"), 1, "2026-12-20T00:10:00Z")
        );
        TicketQueryCriteria criteria = new TicketQueryCriteria(TENANT, "zhangsan", List.of("dev"), SHANGHAI, "P02", null, "CLOSED", "CREATED_AT", "ALL", null, 20, "LIST", Clock.systemUTC());
        ExecuteQuery eq = new ExecuteQuery(criteria, "FILTER_SET", "P02", 20, "默认", null, null, List.of(), List.of(), List.of());

        WorkingStateV2 afterUnavailable = focusReducer.reduce(prev, eq,
                new ExecutionOutcome(UUID.randomUUID(), new TicketQueryResult(QueryOutcome.UNAVAILABLE, "BUSINESS", "v1", OffsetDateTime.now(ZoneOffset.UTC), null, List.of(), "SOURCE_UNAVAILABLE", "不可用")));
        assertThat(afterUnavailable.focusTicketIds()).containsExactly("JG-001", "JG-002");
        assertThat(afterUnavailable.pending()).isNull();

        WorkingStateV2 afterEmpty = focusReducer.reduce(prev, eq,
                new ExecutionOutcome(UUID.randomUUID(), new TicketQueryResult(QueryOutcome.EMPTY, "DEMO", "v1", OffsetDateTime.now(ZoneOffset.UTC), 0, List.of(), null, null)));
        assertThat(afterEmpty.focusTicketIds()).isEmpty();
        assertThat(afterEmpty.lastTotal()).isZero();
    }

    // -------------------------------------------------------------------------
    // 2. M1 真实 PostgreSQL + V2/V1 隔离测试
    // -------------------------------------------------------------------------

    @Test
    void prodModeDisablesV1AndBlankDbReturnsSourceUnavailable() throws Exception {
        new ApplicationContextRunner()
                .withUserConfiguration(ProdBeanConfig.class,
                        BusinessTicketGateway.class,
                        DemoTicketController.class,
                        PortalChatController.class,
                        InternalAgentController.class,
                        PortalMemoryController.class)
                .withPropertyValues(
                        "ebpm.app.mode=prod",
                        "ebpm.demo.enabled=false",
                        "ebpm.legacy-v1.enabled=false",
                        "ebpm.auth.mode=bearer-mtls",
                        "ebpm.auth.allow-dev-header=false",
                        "ebpm.v2.schema.auto-migrate=false"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(BusinessTicketGateway.class);
                    assertThat(ctx).doesNotHaveBean(DemoTicketController.class);
                    assertThat(ctx).doesNotHaveBean(PortalChatController.class);
                    assertThat(ctx).doesNotHaveBean(InternalAgentController.class);
                    assertThat(ctx).doesNotHaveBean(PortalMemoryController.class);
                });

        String dbName = "m1_prod_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try (HikariDataSource ds = createIsolatedDatabase(dbName)) {
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            EbpmProperties prodProps = new EbpmProperties();
            prodProps.getApp().setMode("prod");
            prodProps.getDemo().setEnabled(false);

            V2SchemaMigrationService migrator = new V2SchemaMigrationService(ds, jdbc, prodProps);
            migrator.migrate();

            Integer principals = jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.subject_principal", Integer.class);
            Integer capabilities = jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.capability", Integer.class);
            String bizTicket = jdbc.queryForObject("SELECT to_regclass('biz_ticket')", String.class);
            assertThat(principals).isZero();
            assertThat(capabilities).isZero();
            assertThat(bizTicket).isNull();

            BusinessTicketGateway gw = new BusinessTicketGateway();
            assertThat(gw.isAvailable()).isFalse();
            TicketQueryResult qr = gw.query(new TicketQueryCriteria(TENANT, "u1", List.of("dev"), SHANGHAI, "P02", null, "OPEN", "CREATED_AT", "ALL", null, 20, "LIST", Clock.systemUTC()));
            assertThat(qr.outcome()).isEqualTo(QueryOutcome.UNAVAILABLE);
        } finally {
            dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void demoTicketGatewayTimezoneBoundaryAndEndToEndCoordinatorWorkerSuites() throws Exception {
        String dbName = "m1_demo_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try (HikariDataSource ds = createIsolatedDatabase(dbName)) {
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            ObjectMapper mapper = new ObjectMapper();

            ResourceDatabasePopulator demoSeed = new ResourceDatabasePopulator();
            demoSeed.addScript(new ClassPathResource("schema.sql"));
            demoSeed.addScript(new ClassPathResource("data-demo.sql"));
            demoSeed.setSqlScriptEncoding("UTF-8");
            demoSeed.execute(ds);

            EbpmProperties demoProps = new EbpmProperties();
            demoProps.getApp().setMode("demo");
            demoProps.getDemo().setEnabled(true);
            demoProps.getAuth().setMode("dev-header");
            demoProps.getAuth().setAllowDevHeader(true);
            demoProps.getPrivateMode().setEnabled(true);
            demoProps.getPrivateMode().setBizZeroRetentionVerified(true);
            demoProps.getSecurity().setEncryptionKey("m1-test-encryption-key-2026");

            V2SchemaMigrationService migrator = new V2SchemaMigrationService(ds, jdbc, demoProps);
            migrator.migrate();
            migrator.migrate(); // 校验迁移幂等性

            DemoTicketGateway gateway = new DemoTicketGateway(jdbc, mapper);

            // 验证 Asia/Shanghai 月初零点边界（UTC 11-30 16:05 = 上海 12-01 00:05；UTC 11-30 15:55 = 上海 11-30 23:55）
            jdbc.update("UPDATE biz_ticket SET created_at = '2026-11-30T16:05:00Z'::timestamptz WHERE ticket_id = 'JG-001'");
            jdbc.update("UPDATE biz_ticket SET created_at = '2026-11-30T15:55:00Z'::timestamptz WHERE ticket_id = 'JG-002'");
            Clock decClock = Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC);

            TicketQueryResult monthRes = gateway.query(new TicketQueryCriteria(
                    TENANT, "zhangsan", ZHANGSAN.allowedDepts(), SHANGHAI, "P02", null, "OPEN",
                    "CREATED_AT", "CURRENT_MONTH", List.of("JG-001", "JG-002"), 10, "LIST", decClock
            ));
            assertThat(monthRes.outcome()).isEqualTo(QueryOutcome.OK);
            assertThat(monthRes.total()).isEqualTo(1);
            assertThat(monthRes.rows()).extracting(TicketRowDto::ticketId).containsExactly("JG-001");

            // 验证 COUNT 忽略 limit、EMPTY、与跨部门权限隔离
            TicketQueryResult countRes = gateway.query(new TicketQueryCriteria(
                    TENANT, "zhangsan", ZHANGSAN.allowedDepts(), SHANGHAI, "P02", null, "OPEN",
                    "CREATED_AT", "ALL", null, 2, "COUNT", decClock
            ));
            assertThat(countRes.outcome()).isEqualTo(QueryOutcome.OK);
            assertThat(countRes.total()).isEqualTo(10);
            assertThat(countRes.rows()).isEmpty();

            TicketQueryResult lisiBlocked = gateway.query(new TicketQueryCriteria(
                    TENANT, "lisi", LISI.allowedDepts(), SHANGHAI, "P02", null, "OPEN",
                    "CREATED_AT", "ALL", null, 20, "LIST", decClock
            ));
            assertThat(lisiBlocked.outcome()).isEqualTo(QueryOutcome.EMPTY);

            TicketQueryResult badField = gateway.query(new TicketQueryCriteria(
                    TENANT, "zhangsan", ZHANGSAN.allowedDepts(), SHANGHAI, "P02", null, "OPEN",
                    "INVALID_FIELD", "CURRENT_MONTH", null, 20, "LIST", decClock
            ));
            assertThat(badField.outcome()).isEqualTo(QueryOutcome.UNSUPPORTED_TIME_FILTER);

            // 组装真实的 M1 Engine + Coordinator + Worker + CommitService + SubjectAccessGuard
            CipherService cipher = new CipherService(demoProps);
            CapabilityRegistry capReg = new CapabilityRegistry(jdbc, gateway, demoProps, mapper);
            MemoryReader memReader = new MemoryReader(jdbc, cipher);
            MemoryEngine engine = new MemoryEngine(memReader, memoryResolver, focusReducer, new ResultRenderer(), gateway, cipher, mapper, capReg);
            CommitService commitService = new CommitService(jdbc, cipher, mapper);
            SubjectAccessGuard accessGuard = new SubjectAccessGuard(jdbc);

            AtomicReference<StepPlannerClient> plannerRef = new AtomicReference<>();
            TurnCoordinator coordinator = new TurnCoordinator(
                    jdbc, tx, cipher, mapper, demoProps, capReg, engine,
                    req -> plannerRef.get().decideStep(req), gateway, accessGuard
            );
            TurnWorker worker = new TurnWorker(jdbc, tx, demoProps, cipher, mapper, capReg, engine, coordinator, commitService, accessGuard);

            V2TurnController turnController = new V2TurnController(coordinator);
            V2SessionController sessionController = new V2SessionController(jdbc, cipher, mapper, capReg, gateway, accessGuard, new com.ebpm.memory.v2.service.ArchiveService(jdbc, tx, cipher, mapper));
            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(turnController, sessionController)
                    .setControllerAdvice(new V2ExceptionHandler())
                    .build();

            // 2.1 C04 并发幂等提交同一 Idempotency-Key 到新会话 + KEY_REUSED 409
            String c04Key = "idem-c04-concurrent-key-0001";
            TurnRequestDto firstReq = new TurnRequestDto(
                    null, 0, "NORMAL", "AUTO", "看前3条开发工单",
                    new PageDto("P02", null, "CREATED_AT", "ALL", null)
            );
            List<ReceiptDto> concurrentReceipts = runConcurrently(10, () -> coordinator.submitTurn(ZHANGSAN, c04Key, firstReq));
            assertThat(concurrentReceipts).hasSize(10);
            UUID sharedTurnId = concurrentReceipts.getFirst().turnId();
            UUID sessionId = concurrentReceipts.getFirst().sessionId();
            assertThat(concurrentReceipts).allSatisfy(r -> {
                assertThat(r.turnId()).isEqualTo(sharedTurnId);
                assertThat(r.sessionId()).isEqualTo(sessionId);
            });
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.turn WHERE id = ?", Integer.class, sharedTurnId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.session WHERE id = ?", Integer.class, sessionId)).isEqualTo(1);

            TurnRequestDto reusedDiffBody = new TurnRequestDto(
                    null, 0, "NORMAL", "AUTO", "换个完全不同的问题",
                    new PageDto("P02", null, "CREATED_AT", "ALL", null)
            );
            assertThatThrownBy(() -> coordinator.submitTurn(ZHANGSAN, c04Key, reusedDiffBody))
                    .isInstanceOf(V2ApiException.class)
                    .hasMessageContaining("Idempotency-Key");

            // 2.2 C05 同会话忙碌冲突（active_turn_id 尚未结束时返回 SESSION_BUSY）
            assertThatThrownBy(() -> coordinator.submitTurn(ZHANGSAN, "idem-busy-check-key-0002",
                    new TurnRequestDto(sessionId, 0, "NORMAL", "AUTO", "抢跑下一条", null)))
                    .isInstanceOf(V2ApiException.class)
                    .satisfies(e -> assertThat(((V2ApiException) e).getCode()).isEqualTo("SESSION_BUSY"));

            // 2.3 Worker 执行首轮列表查询（limit=3, total=9 -> focus 为 3 条）
            plannerRef.set(stepReq -> queryP02Step(stepReq, "FILTER_SET", 3, "前3条", null));
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto status1 = coordinator.getTurnStatus(ZHANGSAN, sharedTurnId);
            assertThat(status1.status()).isEqualTo("COMPLETED");
            assertThat(status1.result().evidence().total()).isEqualTo(10);
            assertThat(status1.result().evidence().returned()).isEqualTo(3);
            assertThat(status1.result().sessionVersion()).isEqualTo(1);

            // 验证 C05 过期版本冲突
            assertThatThrownBy(() -> coordinator.submitTurn(ZHANGSAN, "idem-stale-ver-key-0003",
                    new TurnRequestDto(sessionId, 0, "NORMAL", "AUTO", "用旧版本号提交", null)))
                    .isInstanceOf(V2ApiException.class)
                    .satisfies(e -> assertThat(((V2ApiException) e).getCode()).isEqualTo("VERSION_CONFLICT"));

            // 验证已有会话 4 线程同键同体并发提交均返回相同 202 回执（绝不误报 SESSION_BUSY）
            String existingSessKey = "idem-existing-sess-concurrent-01";
            TurnRequestDto secondTurnSameKeyReq = new TurnRequestDto(
                    sessionId, 1, "NORMAL", "AUTO", "这几个的具体负责人是谁？", null
            );
            List<ReceiptDto> existingConcurrent = runConcurrently(4, () -> coordinator.submitTurn(ZHANGSAN, existingSessKey, secondTurnSameKeyReq));
            assertThat(existingConcurrent).hasSize(4);
            UUID sharedClarifyTurnId = existingConcurrent.getFirst().turnId();
            assertThat(existingConcurrent).allSatisfy(r -> {
                assertThat(r.turnId()).isEqualTo(sharedClarifyTurnId);
                assertThat(r.sessionId()).isEqualTo(sessionId);
            });

            // 2.4 两轮指代澄清闭环：模糊“这几个”-> CLARIFY(SCOPE) -> 用户回答“就屏幕上那几个”-> DISPLAYED_IDS(3条)
            ReceiptDto clarifyReceipt = existingConcurrent.getFirst();
            plannerRef.set(stepReq -> {
                assertThat(stepReq.filters()).isNotEmpty(); // N07 验证携带活跃筛选条件
                return queryP02Step(stepReq, "FILTER_SET", null, null, null);
            });
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto clarifyStatus = coordinator.getTurnStatus(ZHANGSAN, clarifyReceipt.turnId());
            assertThat(clarifyStatus.result().verdict()).isEqualTo("CLARIFY");
            assertThat(clarifyStatus.result().sessionVersion()).isEqualTo(2);

            ReceiptDto resumeReceipt = coordinator.submitTurn(ZHANGSAN, "idem-resume-turn-0005",
                    new TurnRequestDto(sessionId, 2, "NORMAL", "AUTO", "就屏幕上那几个", null));
            plannerRef.set(stepReq -> displayedIdsStep(stepReq));
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto resumeStatus = coordinator.getTurnStatus(ZHANGSAN, resumeReceipt.turnId());
            assertThat(resumeStatus.result().kind()).isEqualTo("TICKETS");
            assertThat(resumeStatus.result().evidence().scope()).isEqualTo("DISPLAYED_IDS");
            assertThat(resumeStatus.result().evidence().returned()).isEqualTo(3);
            assertThat(resumeStatus.result().sessionVersion()).isEqualTo(3);

            // 验证 turn.result_json 中不含工单行明文副本
            String rawResultJson = jdbc.queryForObject("SELECT result_json::text FROM memory_v2.turn WHERE id = ?", String.class, resumeReceipt.turnId());
            assertThat(rawResultJson).doesNotContain("JG-00");

            // 验证 PROPOSAL 简称目标持久化 target_flow_id / target_stage_id
            ReceiptDto aliasProposalReceipt = coordinator.submitTurn(ZHANGSAN, "idem-alias-proposal-0005b",
                    new TurnRequestDto(sessionId, 3, "NORMAL", "AUTO", "记住架评指P02技术评审", null));
            plannerRef.set(stepReq -> new StepResponseDto(
                    stepReq.requestRef(),
                    new ActionDto("PROPOSE", null, null, null, null, null, null, null, null, null, null, null,
                            new MutationDto("CREATE", "ALIAS", "架评", "GLOBAL", "P02", "P02", "系统架构设计", "架评指P02技术评审"),
                            null, null, null, null, null, null),
                    List.of(), List.of(), 70, "MEASURED", "v2"
            ));
            assertThat(worker.processNextTurn()).isTrue();
            Map<String, Object> propRow = jdbc.queryForMap(
                    "SELECT target_flow_id, target_stage_id FROM memory_v2.proposal WHERE turn_id = ?",
                    aliasProposalReceipt.turnId()
            );
            assertThat(propRow.get("target_flow_id")).isEqualTo("P02");
            assertThat(propRow.get("target_stage_id")).isEqualTo("系统架构设计");

            // 2.5 READ_ONLY 模式保存消息但打 excluded_from_archive=true 且抑制提案（proposal 总数保持不变）
            ReceiptDto readOnlyReceipt = coordinator.submitTurn(ZHANGSAN, "idem-readonly-turn-0006",
                    new TurnRequestDto(sessionId, 4, "READ_ONLY", "AUTO", "以后默认看4条，这次先按P02查",
                            new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            plannerRef.set(stepReq -> new StepResponseDto(
                    stepReq.requestRef(),
                    new ActionDto("PROPOSE", null, null, null, null, null, null, null,
                            null, null, null, null,
                            new MutationDto("CREATE", "PREFERENCE", "ticket.list.limit", "GLOBAL", "4", null, null, "以后默认看4条"),
                            null, null, null, null, null, null),
                    List.of(), List.of(), 80, "MEASURED", "v2"
            ));
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto roStatus = coordinator.getTurnStatus(ZHANGSAN, readOnlyReceipt.turnId());
            assertThat(roStatus.status()).isEqualTo("COMPLETED");
            assertThat(roStatus.result().proposal()).isNull();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.proposal WHERE turn_id = ?", Integer.class, readOnlyReceipt.turnId())).isZero();
            Boolean excludedFlag = jdbc.queryForObject(
                    "SELECT bool_and(excluded_from_archive) FROM memory_v2.message WHERE turn_id = ?",
                    Boolean.class, readOnlyReceipt.turnId()
            );
            assertThat(excludedFlag).isTrue();

            // 2.6 C09 全链路撤权校验：Turn GET、Session GET 与下一轮发送给模型的 recent/focus 均同步隐藏受影响明细
            TurnStatusDto beforePermChange = coordinator.getTurnStatus(ZHANGSAN, resumeReceipt.turnId());
            assertThat(beforePermChange.result().kind()).isEqualTo("TICKETS");
            jdbc.update("UPDATE memory_v2.subject_principal SET allowed_depts = '', permission_version = permission_version + 1 WHERE tenant_id = ? AND user_id = ?",
                    TENANT, "zhangsan");
            UserContext zhangsanRevoked = new UserContext(TENANT, "zhangsan", "张三", List.of());

            TurnStatusDto afterPermChange = coordinator.getTurnStatus(zhangsanRevoked, resumeReceipt.turnId());
            assertThat(afterPermChange.result().kind()).isEqualTo("NOTICE");
            assertThat(afterPermChange.result().verdict()).isEqualTo("UNAVAILABLE");
            assertThat(afterPermChange.result().evidence()).isNull();

            UserContextHolder.set(zhangsanRevoked);
            @SuppressWarnings("unchecked")
            Map<String, Object> sessionAfterRevoke = sessionController.getSession(sessionId);
            WorkingStateV2 sanitizedWs = (WorkingStateV2) sessionAfterRevoke.get("workingState");
            assertThat(sanitizedWs.focusTicketIds()).isEmpty();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> sessionMsgs = (List<Map<String, Object>>) sessionAfterRevoke.get("messages");
            assertThat(sessionMsgs).noneMatch(m -> String.valueOf(m.get("content")).contains("JG-"));

            // 恢复 zhangsan 部门并递增到 permission_version=3 后提交一轮，验证上一轮被隐藏内容也不会通过 recent 发给模型
            jdbc.update("UPDATE memory_v2.subject_principal SET allowed_depts = '研发部,架构组', permission_version = 3 WHERE tenant_id = ? AND user_id = ?",
                    TENANT, "zhangsan");
            ReceiptDto afterRevokeNextTurn = coordinator.submitTurn(ZHANGSAN, "idem-after-revoke-next-0006b",
                    new TurnRequestDto(sessionId, 5, "NORMAL", "AUTO", "继续聊聊", null));
            plannerRef.set(stepReq -> {
                assertThat(stepReq.focusTicketIds()).isEmpty();
                assertThat(stepReq.recent()).noneMatch(m -> m.content().contains("JG-"));
                return new StepResponseDto(stepReq.requestRef(),
                        new ActionDto("NOTICE", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "SOCIAL"),
                        List.of(), List.of(), 50, "MEASURED", "v2");
            });
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(coordinator.getTurnStatus(ZHANGSAN, afterRevokeNextTurn.turnId()).status()).isEqualTo("COMPLETED");
            jdbc.update("UPDATE memory_v2.subject_principal SET permission_version = 1 WHERE tenant_id = ? AND user_id = ?",
                    TENANT, "zhangsan");

            // 2.7 C06 租约过期直接拒绝对提交、接管后旧代次丢弃 + N10 重试共享 4 次规划上限
            ReceiptDto expiredLeaseDirectReq = coordinator.submitTurn(ZHANGSAN, "idem-expired-lease-commit-0007a",
                    new TurnRequestDto(sessionId, 6, "NORMAL", "AUTO", "看前2条", new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            jdbc.update("UPDATE memory_v2.turn SET state = 'RUNNING', attempt = 1, lease_until = CURRENT_TIMESTAMP - interval '5 seconds', deadline = CURRENT_TIMESTAMP + interval '30 seconds' WHERE id = ?",
                    expiredLeaseDirectReq.turnId());
            TurnContext sameAttemptExpiredCtx = new TurnContext(
                    TENANT, "zhangsan", "张三", ZHANGSAN.allowedDepts(), SHANGHAI, 1L, 1L,
                    sessionId, 6, expiredLeaseDirectReq.turnId(), "NORMAL", "AUTO", "expired lease commit",
                    new PageDto("P02", null, null, null, null), List.of("tickets.list"), Clock.systemUTC()
            );
            assertThat(commitService.commitSuccess(sameAttemptExpiredCtx, 1,
                    new TurnDelta("NOTICE", "SOCIAL", "租约过期仍提交应被拒绝", List.of(), null, null, null, WorkingStateV2.empty(), null, null, List.of()))).isFalse();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.message WHERE turn_id = ?", Integer.class, expiredLeaseDirectReq.turnId())).isZero();

            plannerRef.set(stepReq -> queryP02Step(stepReq, "FILTER_SET", 2, "前2条", null));
            assertThat(worker.processNextTurn()).isTrue(); // 以 attempt=2 接管并提交完成
            Integer attemptFinal = jdbc.queryForObject("SELECT attempt FROM memory_v2.turn WHERE id = ?", Integer.class, expiredLeaseDirectReq.turnId());
            assertThat(attemptFinal).isEqualTo(2);

            // 验证 N10：前 3 步不同只读查找后第 4 次规划遇到可重试异常不再新增 4 轮规划（总规划调用 == 4）
            ReceiptDto budgetTurn = coordinator.submitTurn(ZHANGSAN, "idem-budget-n10-0007b",
                    new TurnRequestDto(sessionId, 7, "NORMAL", "AUTO", "帮我看看这批工单的超期规则和偏好", null));
            AtomicInteger planCalls = new AtomicInteger(0);
            plannerRef.set(stepReq -> {
                int c = planCalls.incrementAndGet();
                if (c == 1) {
                    return new StepResponseDto(stepReq.requestRef(),
                            new ActionDto("GET_FLOW", null, null, null, null, "P02", null, null, null, null, null, null, null, null, null, null, null, null, null),
                            List.of(), List.of(), 40, "MEASURED", "v2");
                }
                if (c == 2) {
                    return new StepResponseDto(stepReq.requestRef(),
                            new ActionDto("GET_FLOW", null, null, null, null, "P05", null, null, null, null, null, null, null, null, null, null, null, null, null),
                            List.of(), List.of(), 40, "MEASURED", "v2");
                }
                if (c == 3) {
                    return new StepResponseDto(stepReq.requestRef(),
                            new ActionDto("LOOKUP_MEMORY", "规则", "PREFERENCE", "偏好", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null),
                            List.of(), List.of(), 40, "MEASURED", "v2");
                }
                throw new StepPlannerClient.StepCallException("MODEL_TIMEOUT", "第4步短暂超时", true, null);
            });
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(planCalls.get()).isEqualTo(4);
            assertThat(coordinator.getTurnStatus(ZHANGSAN, budgetTurn.turnId()).status()).isEqualTo("FAILED");

            // 2.8 C06 整轮超时清道夫 reapExpiredTurns + C10 取消同键跨轮次返回 409 KEY_REUSED
            ReceiptDto timeoutReceipt = coordinator.submitTurn(ZHANGSAN, "idem-timeout-reaper-0008",
                    new TurnRequestDto(sessionId, 7, "NORMAL", "AUTO", "触发超时清道夫", null));
            jdbc.update("UPDATE memory_v2.turn SET deadline = CURRENT_TIMESTAMP - interval '10 seconds' WHERE id = ?", timeoutReceipt.turnId());
            worker.reapExpiredTurns();
            assertThat(coordinator.getTurnStatus(ZHANGSAN, timeoutReceipt.turnId()).status()).isEqualTo("FAILED");
            assertThat(jdbc.queryForObject("SELECT active_turn_id FROM memory_v2.session WHERE id = ?", UUID.class, sessionId)).isNull();

            ReceiptDto cancelReceipt = coordinator.submitTurn(ZHANGSAN, "idem-cancel-race-0009",
                    new TurnRequestDto(sessionId, 7, "NORMAL", "AUTO", "中途取消这轮", null));
            CancelledDto c1 = coordinator.cancelTurn(ZHANGSAN, cancelReceipt.turnId(), "cancel-key-0000000001");
            CancelledDto c2 = coordinator.cancelTurn(ZHANGSAN, cancelReceipt.turnId(), "cancel-key-0000000001");
            assertThat(c1.status()).isEqualTo("CANCELLED");
            assertThat(c2).isEqualTo(c1);

            ReceiptDto otherTurnToCancel = coordinator.submitTurn(ZHANGSAN, "idem-cancel-other-0010",
                    new TurnRequestDto(sessionId, 7, "NORMAL", "AUTO", "另一轮测试复用取消键", null));
            assertThatThrownBy(() -> coordinator.cancelTurn(ZHANGSAN, otherTurnToCancel.turnId(), "cancel-key-0000000001"))
                    .isInstanceOf(V2ApiException.class)
                    .satisfies(e -> assertThat(((V2ApiException) e).getCode()).isEqualTo("KEY_REUSED"));
            coordinator.cancelTurn(ZHANGSAN, otherTurnToCancel.turnId(), "cancel-key-0000000002");

            TurnContext cancelledCtx = new TurnContext(
                    TENANT, "zhangsan", "张三", ZHANGSAN.allowedDepts(), SHANGHAI, 1L, 1L,
                    sessionId, 7, cancelReceipt.turnId(), "NORMAL", "AUTO", "cancel",
                    new PageDto("P02", null, null, null, null), List.of("tickets.list"), Clock.systemUTC()
            );
            assertThat(commitService.commitSuccess(cancelledCtx, 1,
                    new TurnDelta("NOTICE", "SOCIAL", "不应提交", List.of(), null, null, null, WorkingStateV2.empty(), null, null, List.of()))).isFalse();

            // 2.9 M11 & M12 PRIVATE 零落库、Cache-Control: no-store 与未确认禁用不降级
            int sessBefore = jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.session", Integer.class);
            int msgBefore = jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.message", Integer.class);
            int turnBefore = jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.turn", Integer.class);
            int evBefore = jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.evidence", Integer.class);
            plannerRef.set(stepReq -> queryP02Step(stepReq, "FILTER_SET", 2, "前2条", null));

            UserContextHolder.set(ZHANGSAN);
            mockMvc.perform(post("/api/v2/private-turns")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"intent\":\"AUTO\",\"message\":\"看看前2条工单\",\"page\":{\"flowId\":\"P02\",\"period\":\"ALL\"}}"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.kind").value("TICKETS"))
                    .andExpect(jsonPath("$.evidence.returned").value(2));

            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.session", Integer.class)).isEqualTo(sessBefore);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.message", Integer.class)).isEqualTo(msgBefore);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.turn", Integer.class)).isEqualTo(turnBefore);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.evidence", Integer.class)).isEqualTo(evBefore);

            assertThat(new EbpmProperties().getPrivateMode().isEnabled()).isFalse();
            demoProps.getPrivateMode().setEnabled(false);
            mockMvc.perform(post("/api/v2/private-turns")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"intent\":\"AUTO\",\"message\":\"看看前2条工单\"}"))
                    .andExpect(status().is(422))
                    .andExpect(jsonPath("$.code").value("PRIVATE_MODE_UNAVAILABLE"));

            // C03 未知字段与显式 null 严格拒绝，跨主体 404 与 Demo closed_at 校验
            mockMvc.perform(post("/api/v2/turns")
                            .header("Idempotency-Key", "unknown-field-key-0001")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedSessionVersion\":0,\"mode\":\"NORMAL\",\"intent\":\"AUTO\",\"message\":\"hi\",\"extraUnknown\":1}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            mockMvc.perform(post("/api/v2/turns")
                            .header("Idempotency-Key", "explicit-null-key-0002")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"sessionId\":null,\"expectedSessionVersion\":0,\"mode\":\"NORMAL\",\"intent\":\"AUTO\",\"message\":\"hi\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

            DemoTicketService demoTicketService = new DemoTicketService(jdbc);
            assertThat(demoTicketService.simulateCompleteP02(1)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM biz_ticket WHERE closed_at IS NOT NULL", Integer.class)).isEqualTo(1);
            demoTicketService.resetAllDemoTickets();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM biz_ticket WHERE closed_at IS NOT NULL", Integer.class)).isZero();

            // 跨租户同名账号无 X-Tenant-Id 拒绝猜测
            jdbc.update("INSERT INTO memory_v2.subject_principal (tenant_id, user_id, display_name, allowed_depts) VALUES ('other_corp', 'dupuser', '重名A', '研发部'), ('ebpm_corp', 'dupuser', '重名B', '研发部')");
            UserContextFilter ucf = new UserContextFilter(jdbc, demoProps, new BearerTokenVerifier(demoProps, mapper));
            MockHttpServletRequest ambigReq = new MockHttpServletRequest("GET", "/api/v2/capabilities");
            ambigReq.addHeader("X-User-Id", "dupuser");
            MockHttpServletResponse ambigRes = new MockHttpServletResponse();
            ucf.doFilter(ambigReq, ambigRes, new MockFilterChain());
            assertThat(ambigRes.getStatus()).isEqualTo(401);

            UserContextHolder.set(LISI);
            mockMvc.perform(get("/api/v2/sessions/" + sessionId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("NOT_FOUND"));
            mockMvc.perform(get("/api/v2/turns/" + sharedTurnId))
                    .andExpect(status().isNotFound());
            mockMvc.perform(post("/api/v2/turns")
                            .header("Idempotency-Key", "bad-version-key-0001")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"expectedSessionVersion\":1,\"mode\":\"NORMAL\",\"intent\":\"AUTO\",\"message\":\"hi\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

            // 证据过期后 Turn GET 与 Session GET 同样隐藏敏感明细
            jdbc.update("UPDATE memory_v2.evidence SET expires_at = CURRENT_TIMESTAMP - interval '5 minutes' WHERE turn_id = ?", sharedTurnId);
            TurnStatusDto expiredEvTurn = coordinator.getTurnStatus(ZHANGSAN, sharedTurnId);
            assertThat(expiredEvTurn.result().kind()).isEqualTo("NOTICE");
            assertThat(expiredEvTurn.result().verdict()).isEqualTo("UNAVAILABLE");
            UserContextHolder.set(ZHANGSAN);
            @SuppressWarnings("unchecked")
            Map<String, Object> sessAfterExpiry = sessionController.getSession(sessionId);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> msgsAfterExpiry = (List<Map<String, Object>>) sessAfterExpiry.get("messages");
            assertThat(msgsAfterExpiry.stream()
                    .filter(m -> sharedTurnId.equals(m.get("turnId")) && "assistant".equals(m.get("role")))
                    .findFirst().orElseThrow().get("content"))
                    .isEqualTo(SubjectAccessGuard.REDACTED_MESSAGE_PLACEHOLDER);

            // C10 并发同键取消两个不同 Turn：事务首步占坑保证仅一个取消成功，另一个报 409 KEY_REUSED 且保持 QUEUED
            ReceiptDto raceTurn1 = coordinator.submitTurn(ZHANGSAN, "idem-cancel-concurrent-t1",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "并发取消测试A", null));
            ReceiptDto raceTurn2 = coordinator.submitTurn(ZHANGSAN, "idem-cancel-concurrent-t2",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "并发取消测试B", null));
            AtomicInteger cancelIdx = new AtomicInteger(0);
            List<Object> concurrentCancelResults = runConcurrently(2, () -> {
                UUID targetId = cancelIdx.getAndIncrement() == 0 ? raceTurn1.turnId() : raceTurn2.turnId();
                try {
                    return coordinator.cancelTurn(ZHANGSAN, targetId, "concurrent-cancel-shared-key-01");
                } catch (V2ApiException ex) {
                    return ex;
                }
            });
            assertThat(concurrentCancelResults).filteredOn(r -> r instanceof CancelledDto c && "CANCELLED".equals(c.status())).hasSize(1);
            assertThat(concurrentCancelResults).filteredOn(r -> r instanceof V2ApiException ex && "KEY_REUSED".equals(ex.getCode()) && ex.getStatus().value() == 409).hasSize(1);
            String state1 = jdbc.queryForObject("SELECT state FROM memory_v2.turn WHERE id = ?", String.class, raceTurn1.turnId());
            String state2 = jdbc.queryForObject("SELECT state FROM memory_v2.turn WHERE id = ?", String.class, raceTurn2.turnId());
            assertThat(List.of(state1, state2)).containsExactlyInAnyOrder("CANCELLED", "QUEUED");
            UUID remainingQueuedTurnId = "QUEUED".equals(state1) ? raceTurn1.turnId() : raceTurn2.turnId();
            coordinator.cancelTurn(ZHANGSAN, remainingQueuedTurnId, "concurrent-cancel-cleanup-key-02");

            // C03/C11 PostgreSQL 全量关闭能力后（policies 为空）：不预加载 FLOW/PREF/ALIAS，GET_FLOW/USE_SOURCE 均降级 UNSUPPORTED
            jdbc.update("UPDATE memory_v2.capability SET enabled = FALSE");
            ReceiptDto noCapTurn = coordinator.submitTurn(ZHANGSAN, "idem-nocap-e2e-0001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "关闭能力后查架评和流程规则",
                            new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            List<SourceDto> observedSources = new ArrayList<>();
            plannerRef.set(stepReq -> {
                observedSources.addAll(stepReq.sources());
                return new StepResponseDto(stepReq.requestRef(),
                        new ActionDto("GET_FLOW", null, null, null, null, "P02", null, null, null, null, null, null, null, null, null, null, null, null, null),
                        List.of(), List.of(), 50, "MEASURED", "v2");
            });
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(observedSources).isEmpty();
            TurnStatusDto noCapDone = coordinator.getTurnStatus(ZHANGSAN, noCapTurn.turnId());
            assertThat(noCapDone.status()).isEqualTo("COMPLETED");
            assertThat(noCapDone.result().kind()).isEqualTo("NOTICE");
            assertThat(noCapDone.result().verdict()).isEqualTo("UNSUPPORTED");

            // ===== 第二次复验回归 =====
            // #2 能力接口按能力裁剪流程目录：全部关闭 → 空；仅关 flow.read → 只有编号与名称
            UserContextHolder.set(ZHANGSAN);
            mockMvc.perform(get("/api/v2/capabilities"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.capabilities.length()").value(0))
                    .andExpect(jsonPath("$.flows.length()").value(0));
            jdbc.update("UPDATE memory_v2.capability SET enabled = TRUE");
            jdbc.update("UPDATE memory_v2.capability SET enabled = FALSE WHERE intent = 'flow.read'");
            mockMvc.perform(get("/api/v2/capabilities"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.flows[0].flowId").exists())
                    .andExpect(jsonPath("$.flows[0].flowName").exists())
                    .andExpect(jsonPath("$.flows[0].overdueRule").doesNotExist())
                    .andExpect(jsonPath("$.flows[0].stages").doesNotExist());
            jdbc.update("UPDATE memory_v2.capability SET enabled = TRUE");
            mockMvc.perform(get("/api/v2/capabilities"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.flows[0].overdueRule").exists());

            // #3 关闭能力后：重读旧轮次、会话回放、下一轮模型历史均不再含旧来源原文
            ReceiptDto histTurn = coordinator.submitTurn(ZHANGSAN, "idem-hist-source-0001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "当前流程的滞后规则是什么",
                            new PageDto("P02", null, null, null, null)));
            plannerRef.set(stepReq -> new StepResponseDto(stepReq.requestRef(),
                    new ActionDto("USE_SOURCE", null, null, null, null, null, null, null, null, null, null,
                            null, null, null, null, "f1", "FLOW_RULE", null, null),
                    List.of("f1"), List.of(), 50, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto histDone = coordinator.getTurnStatus(ZHANGSAN, histTurn.turnId());
            assertThat(histDone.status()).isEqualTo("COMPLETED");
            assertThat(histDone.result().kind()).isEqualTo("SOURCE");
            assertThat(histDone.result().verdict()).isEqualTo("VERIFIED");
            assertThat(histDone.result().text()).contains("满 1 天");

            jdbc.update("UPDATE memory_v2.capability SET enabled = FALSE WHERE intent = 'flow.read'");
            TurnStatusDto histReread = coordinator.getTurnStatus(ZHANGSAN, histTurn.turnId());
            assertThat(histReread.result().kind()).isEqualTo("NOTICE");
            assertThat(histReread.result().verdict()).isEqualTo("UNAVAILABLE");
            assertThat(histReread.result().text()).doesNotContain("满 1 天");
            assertThat(histReread.result().proofs()).isNull();
            UserContextHolder.set(ZHANGSAN);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> histMsgs = (List<Map<String, Object>>) sessionController.getSession(histTurn.sessionId()).get("messages");
            assertThat(histMsgs).filteredOn(m -> "assistant".equals(m.get("role"))).isNotEmpty()
                    .allSatisfy(m -> assertThat(m.get("content")).isEqualTo(SubjectAccessGuard.CAPABILITY_REDACTED_PLACEHOLDER));

            ReceiptDto histNext = coordinator.submitTurn(ZHANGSAN, "idem-hist-source-0002",
                    new TurnRequestDto(histTurn.sessionId(), 1, "NORMAL", "AUTO", "你好", null));
            List<HistoryMessageDto> capturedRecent = new ArrayList<>();
            plannerRef.set(stepReq -> {
                capturedRecent.addAll(stepReq.recent());
                return new StepResponseDto(stepReq.requestRef(),
                        new ActionDto("NOTICE", null, null, null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, "SOCIAL"),
                        List.of(), List.of(), 30, "MEASURED", "v2");
            });
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(coordinator.getTurnStatus(ZHANGSAN, histNext.turnId()).status()).isEqualTo("COMPLETED");
            assertThat(capturedRecent).isNotEmpty();
            assertThat(capturedRecent).noneMatch(h -> h.content().contains("满 1 天"));
            jdbc.update("UPDATE memory_v2.capability SET enabled = TRUE");

            // #1a 执行中（第 1 步模型返回前）关闭全部能力：引用来源不得成为 VERIFIED
            ReceiptDto midTurn = coordinator.submitTurn(ZHANGSAN, "idem-midturn-cap-0001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "当前流程的滞后规则是什么",
                            new PageDto("P02", null, null, null, null)));
            plannerRef.set(stepReq -> {
                jdbc.update("UPDATE memory_v2.capability SET enabled = FALSE");
                return new StepResponseDto(stepReq.requestRef(),
                        new ActionDto("USE_SOURCE", null, null, null, null, null, null, null, null, null, null,
                                null, null, null, null, "f1", "FLOW_RULE", null, null),
                        List.of("f1"), List.of(), 50, "MEASURED", "v2");
            });
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto midDone = coordinator.getTurnStatus(ZHANGSAN, midTurn.turnId());
            assertThat(midDone.status()).isEqualTo("COMPLETED");
            assertThat(midDone.result().verdict()).isNotEqualTo("VERIFIED");
            assertThat(midDone.result().text()).doesNotContain("满 1 天");
            jdbc.update("UPDATE memory_v2.capability SET enabled = TRUE");

            // #1b 第 1 步后关闭 flow.read：第 2 步发给模型的能力、来源与观察值均不再含流程资料
            ReceiptDto midTurn2 = coordinator.submitTurn(ZHANGSAN, "idem-midturn-cap-0002",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "看看我的默认偏好",
                            new PageDto("P02", null, null, null, null)));
            List<StepRequestDto> midReqs = new ArrayList<>();
            plannerRef.set(stepReq -> {
                midReqs.add(stepReq);
                if (midReqs.size() == 1) {
                    jdbc.update("UPDATE memory_v2.capability SET enabled = FALSE WHERE intent = 'flow.read'");
                    return new StepResponseDto(stepReq.requestRef(),
                            new ActionDto("LOOKUP_MEMORY", "偏好", "PREFERENCE", "偏好", null, null, null, null, null, null, null,
                                    null, null, null, null, null, null, null, null),
                            List.of(), List.of(), 40, "MEASURED", "v2");
                }
                return new StepResponseDto(stepReq.requestRef(),
                        new ActionDto("NOTICE", null, null, null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, "SOCIAL"),
                        List.of(), List.of(), 30, "MEASURED", "v2");
            });
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(coordinator.getTurnStatus(ZHANGSAN, midTurn2.turnId()).status()).isEqualTo("COMPLETED");
            assertThat(midReqs).hasSize(2);
            assertThat(midReqs.get(0).sources()).anyMatch(s -> "FLOW".equals(s.kind()));
            assertThat(midReqs.get(1).capabilities()).doesNotContain("flow.read");
            assertThat(midReqs.get(1).sources()).noneMatch(s -> "FLOW".equals(s.kind()));
            assertThat(midReqs.get(1).observations()).allSatisfy(o -> assertThat(o.items()).noneMatch(i -> "FLOW".equals(i.kind())));
            jdbc.update("UPDATE memory_v2.capability SET enabled = TRUE");

            // ===== 第三次复验修复回归：撤权后工作状态编号清理 & 执行中撤权历史刷新 =====
            // 1. 查询 10 条工单后关闭全部能力：会话详情与下一轮模型输入中旧工单编号、总数、查询引用均被清除
            ReceiptDto tenTurn = coordinator.submitTurn(ZHANGSAN, "idem-ten-tickets-0001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "列出当前流程全部未办结工单",
                            new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            plannerRef.set(stepReq -> queryP02Step(stepReq, "FILTER_SET", null, null, null));
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto tenDone = coordinator.getTurnStatus(ZHANGSAN, tenTurn.turnId());
            assertThat(tenDone.result().evidence().total()).isEqualTo(10);
            List<String> tenTicketIds = tenDone.result().evidence().rows().stream().map(TicketRowDto::ticketId).toList();
            assertThat(tenTicketIds).hasSize(10);

            UserContextHolder.set(ZHANGSAN);
            WorkingStateV2 wsWithList = (WorkingStateV2) sessionController.getSession(tenTurn.sessionId()).get("workingState");
            assertThat(wsWithList.focusTicketIds()).containsExactlyElementsOf(tenTicketIds);

            // 1. 仅保留 tickets.count 时：会话详情隐藏编号但保留汇总条件，旧页面回传 page.selectedTicketIds 既不发给模型也不能扩大为全集，合法统计仍可执行
            jdbc.update("UPDATE memory_v2.capability SET enabled = FALSE WHERE intent = 'tickets.list'");
            UserContextHolder.set(ZHANGSAN);
            WorkingStateV2 wsCountOnly = (WorkingStateV2) sessionController.getSession(tenTurn.sessionId()).get("workingState");
            assertThat(wsCountOnly.focusTicketIds()).isEmpty();
            assertThat(wsCountOnly.activeFilters()).containsEntry("flowId", "P02");

            ReceiptDto pagePassbackTurn = coordinator.submitTurn(ZHANGSAN, "idem-count-only-passback-0003",
                    new TurnRequestDto(tenTurn.sessionId(), 1, "NORMAL", "AUTO", "只看刚才展示的那些一共几条",
                            new PageDto("P02", null, "CREATED_AT", "ALL", List.of("JG-001", "JG-002"))));
            List<StepRequestDto> countOnlyReqs = new ArrayList<>();
            plannerRef.set(stepReq -> {
                countOnlyReqs.add(stepReq);
                return new StepResponseDto(stepReq.requestRef(),
                        new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                                new PageDto("P02", null, "CREATED_AT", "ALL", List.of("JG-001", "JG-002")),
                                "OPEN", null, "DISPLAYED_IDS", null, null, "COUNT",
                                new QueryBasisDto(
                                        new QueryOriginDto("USER", "几条", null),
                                        new QueryOriginDto("USER", "刚才展示的那些", null),
                                        new QueryOriginDto("PAGE", null, null),
                                        null,
                                        new QueryOriginDto("PAGE", null, null),
                                        new QueryOriginDto("PAGE", null, null),
                                        new QueryOriginDto("PAGE", null, null),
                                        null, null
                                ),
                                null, null, null, null),
                        List.of(), List.of(), 80, "MEASURED", "v2");
            });
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(countOnlyReqs).hasSize(1);
            assertThat(countOnlyReqs.getFirst().page().selectedTicketIds()).isNull();
            TurnStatusDto passbackDone = coordinator.getTurnStatus(ZHANGSAN, pagePassbackTurn.turnId());
            assertThat(passbackDone.result().kind()).isEqualTo("NOTICE");
            assertThat(passbackDone.result().verdict()).isEqualTo("CLARIFY");
            assertThat(passbackDone.result().evidence()).isNull();

            ReceiptDto validCountTurn = coordinator.submitTurn(ZHANGSAN, "idem-count-only-valid-0004",
                    new TurnRequestDto(tenTurn.sessionId(), 2, "NORMAL", "AUTO", "统计P02全部未办结工单一共几条",
                            new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            plannerRef.set(stepReq -> new StepResponseDto(stepReq.requestRef(),
                    new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                            new PageDto("P02", null, "CREATED_AT", "ALL", null),
                            "OPEN", null, "FILTER_SET", null, null, "COUNT",
                            new QueryBasisDto(
                                    new QueryOriginDto("USER", "一共几条", null),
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
            assertThat(worker.processNextTurn()).isTrue();
            TurnStatusDto validCountDone = coordinator.getTurnStatus(ZHANGSAN, validCountTurn.turnId());
            assertThat(validCountDone.result().kind()).isEqualTo("TICKETS");
            assertThat(validCountDone.result().verdict()).isEqualTo("VERIFIED");
            assertThat(validCountDone.result().evidence().total()).isEqualTo(10);

            // 2. 查询 10 条后关闭全部能力：会话详情与下一轮模型输入中旧工单编号、筛选、总数、查询引用均被清除
            jdbc.update("UPDATE memory_v2.capability SET enabled = TRUE");
            ReceiptDto tenTurn2 = coordinator.submitTurn(ZHANGSAN, "idem-ten-tickets-0005",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "列出当前流程全部未办结工单",
                            new PageDto("P02", null, "CREATED_AT", "ALL", null)));
            plannerRef.set(stepReq -> queryP02Step(stepReq, "FILTER_SET", null, null, null));
            assertThat(worker.processNextTurn()).isTrue();

            jdbc.update("UPDATE memory_v2.capability SET enabled = FALSE");
            UserContextHolder.set(ZHANGSAN);
            WorkingStateV2 wsAllOff = (WorkingStateV2) sessionController.getSession(tenTurn2.sessionId()).get("workingState");
            assertThat(wsAllOff.focusTicketIds()).isEmpty();
            assertThat(wsAllOff.activeFilters()).isEmpty();
            assertThat(wsAllOff.lastTotal()).isNull();
            assertThat(wsAllOff.lastQueryRef()).isNull();
            assertThat(wsAllOff.lastScope()).isNull();

            ReceiptDto afterAllOff = coordinator.submitTurn(ZHANGSAN, "idem-ten-tickets-after-off-0002",
                    new TurnRequestDto(tenTurn2.sessionId(), 1, "NORMAL", "AUTO", "刚才那批工单里有哪些", null));
            List<StepRequestDto> afterOffReqs = new ArrayList<>();
            plannerRef.set(stepReq -> {
                afterOffReqs.add(stepReq);
                return new StepResponseDto(stepReq.requestRef(),
                        new ActionDto("NOTICE", null, null, null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, "UNSUPPORTED"),
                        List.of(), List.of(), 30, "MEASURED", "v2");
            });
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(afterOffReqs).hasSize(1);
            StepRequestDto offReq = afterOffReqs.getFirst();
            assertThat(offReq.focusTicketIds()).isEmpty();
            assertThat(offReq.filters()).isEmpty();
            String offSerialized = mapper.writeValueAsString(offReq);
            for (String tid : tenTicketIds) {
                assertThat(offSerialized).doesNotContain(tid);
            }

            // 3. 历史已有 P05 规则回答，新一轮第 1 步执行期间关闭 flow.read：第 2 步模型输入不含旧规则且消息序号连续
            jdbc.update("UPDATE memory_v2.capability SET enabled = TRUE");
            ReceiptDto p05HistTurn = coordinator.submitTurn(ZHANGSAN, "idem-p05-hist-0001",
                    new TurnRequestDto(null, 0, "NORMAL", "AUTO", "P05流程的滞后规则是什么",
                            new PageDto("P05", null, null, null, null)));
            plannerRef.set(stepReq -> new StepResponseDto(stepReq.requestRef(),
                    new ActionDto("USE_SOURCE", null, null, null, null, null, null, null, null, null, null,
                            null, null, null, null, "f1", "FLOW_RULE", null, null),
                    List.of("f1"), List.of(), 50, "MEASURED", "v2"));
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(coordinator.getTurnStatus(ZHANGSAN, p05HistTurn.turnId()).result().text()).contains("满 2 天");

            ReceiptDto p05NextTurn = coordinator.submitTurn(ZHANGSAN, "idem-p05-midturn-0002",
                    new TurnRequestDto(p05HistTurn.sessionId(), 1, "NORMAL", "AUTO", "再查一下我的偏好设置", null));
            List<StepRequestDto> midHistReqs = new ArrayList<>();
            plannerRef.set(stepReq -> {
                midHistReqs.add(stepReq);
                if (midHistReqs.size() == 1) {
                    jdbc.update("UPDATE memory_v2.capability SET enabled = FALSE WHERE intent = 'flow.read'");
                    return new StepResponseDto(stepReq.requestRef(),
                            new ActionDto("LOOKUP_MEMORY", "偏好", "PREFERENCE", "偏好", null, null, null, null, null, null, null,
                                    null, null, null, null, null, null, null, null),
                            List.of(), List.of(), 40, "MEASURED", "v2");
                }
                return new StepResponseDto(stepReq.requestRef(),
                        new ActionDto("NOTICE", null, null, null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, "SOCIAL"),
                        List.of(), List.of(), 30, "MEASURED", "v2");
            });
            assertThat(worker.processNextTurn()).isTrue();
            assertThat(coordinator.getTurnStatus(ZHANGSAN, p05NextTurn.turnId()).status()).isEqualTo("COMPLETED");
            assertThat(midHistReqs).hasSize(2);
            assertThat(midHistReqs.get(0).recent()).anyMatch(h -> h.content().contains("满 2 天"));
            assertThat(midHistReqs.get(1).capabilities()).doesNotContain("flow.read");
            assertThat(midHistReqs.get(1).recent()).hasSize(2);
            assertThat(midHistReqs.get(1).recent().get(0).seq()).isEqualTo(1);
            assertThat(midHistReqs.get(1).recent().get(1).seq()).isEqualTo(2);
            assertThat(midHistReqs.get(1).recent().get(1).content()).isEqualTo(SubjectAccessGuard.CAPABILITY_REDACTED_PLACEHOLDER);
            assertThat(midHistReqs.get(1).recent()).noneMatch(h -> h.content().contains("满 2 天"));

            // 4. 存在非空滚动摘要且能力收窄时：直接中止并返回 CAPABILITY_CHANGED，不再发出第 2 次模型请求
            AtomicInteger summaryStepCalls = new AtomicInteger(0);
            plannerRef.set(stepReq -> {
                if (summaryStepCalls.incrementAndGet() == 1) {
                    jdbc.update("UPDATE memory_v2.capability SET enabled = FALSE WHERE intent = 'memory.alias.read'");
                    return new StepResponseDto(stepReq.requestRef(),
                            new ActionDto("LOOKUP_MEMORY", "偏好", "PREFERENCE", "偏好", null, null, null, null, null, null, null,
                                    null, null, null, null, null, null, null, null),
                            List.of(), List.of(), 40, "MEASURED", "v2");
                }
                return new StepResponseDto(stepReq.requestRef(),
                        new ActionDto("NOTICE", null, null, null, null, null, null, null, null, null, null,
                                null, null, null, null, null, null, null, "SOCIAL"),
                        List.of(), List.of(), 30, "MEASURED", "v2");
            });
            RecallSnapshot summarySnap = new RecallSnapshot(
                    "历史滚动摘要内容", List.of(), WorkingStateV2.empty(), Map.of(), null, null, null, null
            );
            TurnContext summaryCtx = sampleContext(
                    "NORMAL", "AUTO", "看看我的偏好",
                    new PageDto(null, null, null, null, null),
                    List.of("memory.preference.read", "memory.alias.read")
            );
            assertThatThrownBy(() -> coordinator.executeLoop(summaryCtx, summarySnap, Instant.now().plusSeconds(20)))
                    .isInstanceOf(StepPlannerClient.StepCallException.class)
                    .satisfies(e -> assertThat(((StepPlannerClient.StepCallException) e).getCode()).isEqualTo("CAPABILITY_CHANGED"));
            assertThat(summaryStepCalls.get()).isEqualTo(1);

            jdbc.update("UPDATE memory_v2.capability SET enabled = TRUE");
        } finally {
            dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void springTransactionalProxyRollsBackCommitAtomically() throws Exception {
        String dbName = "m1_tx_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        try (HikariDataSource ds = createIsolatedDatabase(dbName)) {
            JdbcTemplate rawJdbc = new JdbcTemplate(ds);
            EbpmProperties props = new EbpmProperties();
            props.getSecurity().setEncryptionKey("m1-tx-rollback-test-key");
            new V2SchemaMigrationService(ds, rawJdbc, props).migrate();
            rawJdbc.update("INSERT INTO memory_v2.subject_principal (tenant_id, user_id, display_name, allowed_depts) VALUES (?, ?, ?, ?)",
                    TENANT, "zhangsan", "张三", "研发部");

            // 通过真实 Spring @EnableTransactionManagement 代理包装 CommitService，并在更新 session 版本前注入异常（C07）
            JdbcTemplate faultInjectingJdbc = new JdbcTemplate(ds) {
                @Override
                public int update(String sql, Object... args) {
                    if (sql != null && sql.contains("UPDATE memory_v2.session") && sql.contains("SET version = ?")) {
                        throw new IllegalStateException("模拟提交事务后半段故障");
                    }
                    return super.update(sql, args);
                }
            };
            var springCtx = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
            springCtx.getBeanFactory().registerSingleton("dataSource", ds);
            springCtx.getBeanFactory().registerSingleton("transactionManager", new DataSourceTransactionManager(ds));
            springCtx.getBeanFactory().registerSingleton("jdbcTemplate", faultInjectingJdbc);
            springCtx.getBeanFactory().registerSingleton("cipherService", new CipherService(props));
            springCtx.getBeanFactory().registerSingleton("objectMapper", new ObjectMapper());
            springCtx.register(TxProxyConfig.class, CommitService.class);
            springCtx.refresh();

            try {
                UUID sid = UUID.randomUUID();
                UUID tid = UUID.randomUUID();
                rawJdbc.update("INSERT INTO memory_v2.session (id, tenant_id, user_id, title, version, last_seq, covered_seq, active_turn_id) VALUES (?, ?, ?, '新对话', 0, 0, 0, ?)",
                        sid, TENANT, "zhangsan", tid);
                rawJdbc.update("INSERT INTO memory_v2.turn (id, session_id, tenant_id, user_id, request_key, body_hash, expected_version, mode, intent, state, attempt, lease_until, deadline, input_cipher) VALUES (?, ?, ?, ?, 'tx-rollback-key-0001', 'h', 0, 'NORMAL', 'AUTO', 'RUNNING', 1, CURRENT_TIMESTAMP + interval '20 seconds', CURRENT_TIMESTAMP + interval '40 seconds', '')",
                        tid, sid, TENANT, "zhangsan");

                CommitService proxiedCommit = springCtx.getBean(CommitService.class);
                TurnContext ctx = new TurnContext(
                        TENANT, "zhangsan", "张三", List.of("研发部"), SHANGHAI, 1L, 1L,
                        sid, 0, tid, "NORMAL", "AUTO", "回滚测试", new PageDto(null, null, null, null, null), List.of("tickets.list", "memory.propose"), Clock.systemUTC()
                );
                EvidenceDto ev = new EvidenceDto(UUID.randomUUID(), "DEMO", "2026-12-21T10:00:00Z", "FILTER_SET", "ALL", "v1", 1, 1, List.of());
                ProposalDto prop = new ProposalDto(UUID.randomUUID(), "CREATE", "ALIAS", "架评", "GLOBAL", null, "P02", "架评", 0, "2026-12-22T10:00:00Z");
                TurnDelta delta = new TurnDelta("TICKETS", "VERIFIED", "测试正文", List.of(), ev, null, prop, WorkingStateV2.empty(), "fd", "[]", List.of(), "P02", "系统架构设计");

                assertThatThrownBy(() -> proxiedCommit.commitSuccess(ctx, 1, delta))
                        .isInstanceOf(IllegalStateException.class);

                // 消息、证据、提案、会话版本号与活跃轮次必须全部保持回滚前原样（0 半条记录）
                assertThat(rawJdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.message", Integer.class)).isZero();
                assertThat(rawJdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.evidence", Integer.class)).isZero();
                assertThat(rawJdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.proposal", Integer.class)).isZero();
                assertThat(rawJdbc.queryForObject("SELECT version FROM memory_v2.session WHERE id = ?", Integer.class, sid)).isZero();
                assertThat(rawJdbc.queryForObject("SELECT state FROM memory_v2.turn WHERE id = ?", String.class, tid)).isEqualTo("RUNNING");

                // 提交时所需能力已关闭：事务内拒绝提交，轮次标记 CAPABILITY_CHANGED，不落消息/证据/提案
                CommitService plainCommit = new CommitService(rawJdbc, new CipherService(props), new ObjectMapper());
                UUID sidCap = UUID.randomUUID();
                UUID tidCap = UUID.randomUUID();
                rawJdbc.update("INSERT INTO memory_v2.session (id, tenant_id, user_id, title, version, last_seq, covered_seq, active_turn_id) VALUES (?, ?, ?, '新对话', 0, 0, 0, ?)",
                        sidCap, TENANT, "zhangsan", tidCap);
                rawJdbc.update("INSERT INTO memory_v2.turn (id, session_id, tenant_id, user_id, request_key, body_hash, expected_version, mode, intent, state, attempt, lease_until, deadline, input_cipher) VALUES (?, ?, ?, ?, 'tx-capability-key-0002', 'h', 0, 'NORMAL', 'AUTO', 'RUNNING', 1, CURRENT_TIMESTAMP + interval '20 seconds', CURRENT_TIMESTAMP + interval '40 seconds', '')",
                        tidCap, sidCap, TENANT, "zhangsan");
                TurnContext capCtx = new TurnContext(
                        TENANT, "zhangsan", "张三", List.of("研发部"), SHANGHAI, 1L, 1L,
                        sidCap, 0, tidCap, "NORMAL", "AUTO", "能力关闭提交测试", new PageDto(null, null, null, null, null), List.of("tickets.count"), Clock.systemUTC()
                );
                TurnDelta capDelta = new TurnDelta("TICKETS", "VERIFIED", "不应提交", List.of(), ev, null, null, WorkingStateV2.empty(), "fd", "[]", List.of())
                        .withRequiredCapabilities(Set.of("tickets.list"));
                assertThat(plainCommit.commitSuccess(capCtx, 1, capDelta)).isFalse();
                assertThat(rawJdbc.queryForObject("SELECT state FROM memory_v2.turn WHERE id = ?", String.class, tidCap)).isEqualTo("FAILED");
                assertThat(rawJdbc.queryForObject("SELECT error_code FROM memory_v2.turn WHERE id = ?", String.class, tidCap)).isEqualTo("CAPABILITY_CHANGED");
                assertThat(rawJdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.message WHERE turn_id = ?", Integer.class, tidCap)).isZero();
                assertThat(rawJdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.evidence WHERE turn_id = ?", Integer.class, tidCap)).isZero();

                // 附带提案但提交上下文无 memory.propose：同样拒绝，提案表无新增
                UUID sidProp = UUID.randomUUID();
                UUID tidProp = UUID.randomUUID();
                rawJdbc.update("INSERT INTO memory_v2.session (id, tenant_id, user_id, title, version, last_seq, covered_seq, active_turn_id) VALUES (?, ?, ?, '新对话', 0, 0, 0, ?)",
                        sidProp, TENANT, "zhangsan", tidProp);
                rawJdbc.update("INSERT INTO memory_v2.turn (id, session_id, tenant_id, user_id, request_key, body_hash, expected_version, mode, intent, state, attempt, lease_until, deadline, input_cipher) VALUES (?, ?, ?, ?, 'tx-propose-key-0003', 'h', 0, 'NORMAL', 'AUTO', 'RUNNING', 1, CURRENT_TIMESTAMP + interval '20 seconds', CURRENT_TIMESTAMP + interval '40 seconds', '')",
                        tidProp, sidProp, TENANT, "zhangsan");
                TurnContext propCtx = new TurnContext(
                        TENANT, "zhangsan", "张三", List.of("研发部"), SHANGHAI, 1L, 1L,
                        sidProp, 0, tidProp, "NORMAL", "AUTO", "提案能力关闭提交测试", new PageDto(null, null, null, null, null), List.of("tickets.list"), Clock.systemUTC()
                );
                ProposalDto propNoCap = new ProposalDto(UUID.randomUUID(), "CREATE", "ALIAS", "架评", "GLOBAL", null, "P02", "架评", 0, "2026-12-22T10:00:00Z");
                TurnDelta propDelta = new TurnDelta("TICKETS", "VERIFIED", "不应提交", List.of(), ev, null, propNoCap, WorkingStateV2.empty(), "fd", "[]", List.of(), "P02", null);
                assertThat(plainCommit.commitSuccess(propCtx, 1, propDelta)).isFalse();
                assertThat(rawJdbc.queryForObject("SELECT error_code FROM memory_v2.turn WHERE id = ?", String.class, tidProp)).isEqualTo("CAPABILITY_CHANGED");
                assertThat(rawJdbc.queryForObject("SELECT COUNT(*) FROM memory_v2.proposal", Integer.class)).isZero();
            } finally {
                springCtx.close();
            }
        } finally {
            dropDatabaseQuietly(dbName);
        }
    }

    @Configuration
    @org.springframework.transaction.annotation.EnableTransactionManagement
    static class TxProxyConfig {}

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static StepResponseDto queryP02Step(StepRequestDto stepReq, String scope, Integer limit, String limitExcerpt, List<String> ticketIds) {
        boolean isFollowUp = stepReq.focusTicketIds() != null && !stepReq.focusTicketIds().isEmpty();
        String df = stepReq.page().dateField() != null ? stepReq.page().dateField() : (isFollowUp ? "CREATED_AT" : null);
        String pr = stepReq.page().period() != null ? stepReq.page().period() : (isFollowUp ? "ALL" : null);
        QueryBasisDto basis = new QueryBasisDto(
                new QueryOriginDto("USER", stepReq.message().substring(0, Math.min(2, stepReq.message().length())), null),
                new QueryOriginDto("USER", stepReq.message().substring(0, Math.min(2, stepReq.message().length())), null),
                new QueryOriginDto(isFollowUp && stepReq.page().flowId() == null ? "FOCUS" : "PAGE", null, null),
                null,
                df != null ? new QueryOriginDto(stepReq.page().dateField() != null ? "PAGE" : "FOCUS", null, null) : null,
                pr != null ? new QueryOriginDto(stepReq.page().period() != null ? "PAGE" : "FOCUS", null, null) : null,
                null,
                new QueryOriginDto(isFollowUp ? "FOCUS" : "USER", isFollowUp ? null : "工单", null),
                limit != null ? new QueryOriginDto("USER", limitExcerpt, null) : null
        );
        return new StepResponseDto(
                stepReq.requestRef(),
                new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                        new PageDto("P02", null, df, pr, ticketIds),
                        "OPEN", limit, scope, null, null, "LIST", basis, null, null, null, null),
                List.of(), List.of(), 120, "MEASURED", "v2"
        );
    }

    private static StepResponseDto displayedIdsStep(StepRequestDto stepReq) {
        QueryBasisDto basis = new QueryBasisDto(
                new QueryOriginDto("USER", "那几个", null),
                new QueryOriginDto("FOCUS", null, null),
                new QueryOriginDto("FOCUS", null, null),
                null, null, null,
                new QueryOriginDto("FOCUS", null, null),
                null, null
        );
        return new StepResponseDto(
                stepReq.requestRef(),
                new ActionDto("QUERY_TICKETS", null, null, null, null, null, null,
                        new PageDto("P02", null, null, null, stepReq.focusTicketIds()),
                        null, null, "DISPLAYED_IDS", null, null, "LIST", basis, null, null, null, null),
                List.of(), List.of(), 140, "MEASURED", "v2"
        );
    }

    private static MemoryRecord prefRecord(String scopeKind, String scopeId, String val, int version) {
        return new MemoryRecord(
                UUID.randomUUID(), version, "PREFERENCE", scopeKind, scopeId,
                "ticket.list.limit", "ticket.list.limit", val, null, null, null, null
        );
    }

    private static TurnContext sampleContext(String mode, String intent, String message, PageDto page, List<String> caps) {
        return new TurnContext(
                TENANT, "zhangsan", "张三", ZHANGSAN.allowedDepts(), SHANGHAI, 1L, 1L,
                UUID.randomUUID(), 1, UUID.randomUUID(), mode, intent, message, page, caps, Clock.systemUTC()
        );
    }

    private static <T> List<T> runConcurrently(int threads, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return task.call();
                }));
            }
            ready.await();
            go.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static String resolveDbPassword() {
        String pw = System.getenv("DB_PASSWORD");
        assertThat(pw)
                .withFailMessage("请通过环境变量 DB_PASSWORD 提供本地 PostgreSQL 测试口令后再运行 M1 PostgreSQL 集成测试")
                .isNotBlank();
        return pw;
    }

    private static HikariDataSource createIsolatedDatabase(String dbName) throws Exception {
        String pw = resolveDbPassword();
        try (Connection conn = DriverManager.getConnection("jdbc:postgresql://localhost:5432/postgres", "postgres", pw);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)");
            st.execute("CREATE DATABASE " + dbName);
        }
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:postgresql://localhost:5432/" + dbName);
        cfg.setUsername("postgres");
        cfg.setPassword(pw);
        cfg.setMaximumPoolSize(14);
        cfg.setMinimumIdle(2);
        return new HikariDataSource(cfg);
    }

    private static void dropDatabaseQuietly(String dbName) {
        String pw = System.getenv("DB_PASSWORD");
        if (pw == null || pw.isBlank()) return;
        try (Connection conn = DriverManager.getConnection("jdbc:postgresql://localhost:5432/postgres", "postgres", pw);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + dbName + " WITH (FORCE)");
        } catch (Exception ignored) {
        }
    }

    @Configuration
    @org.springframework.boot.context.properties.EnableConfigurationProperties(EbpmProperties.class)
    static class ProdBeanConfig {
        @Bean
        JdbcTemplate jdbcTemplate() {
            return new JdbcTemplate() {
                @Override
                public void afterPropertiesSet() {}
            };
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        com.ebpm.memory.service.DemoTicketService demoTicketService(JdbcTemplate jdbc) {
            return new com.ebpm.memory.service.DemoTicketService(jdbc);
        }

        @Bean
        com.ebpm.memory.service.TicketBizService ticketBizService(JdbcTemplate jdbc, ObjectMapper om) {
            return new com.ebpm.memory.service.TicketBizService(jdbc, om);
        }

        @Bean
        com.ebpm.memory.service.MemoryService memoryService(JdbcTemplate jdbc, ObjectMapper om) {
            return new com.ebpm.memory.service.MemoryService(jdbc, om);
        }

        @Bean
        com.ebpm.memory.service.SessionService sessionService(JdbcTemplate jdbc, ObjectMapper om) {
            return new com.ebpm.memory.service.SessionService(jdbc, om);
        }
    }
}
