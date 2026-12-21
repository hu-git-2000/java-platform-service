package com.ebpm.memory;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.config.EnvironmentModeGuard;
import com.ebpm.memory.config.UserContextFilter;
import com.ebpm.memory.config.UserContextHolder;
import com.ebpm.memory.security.BearerTokenVerifier;
import com.ebpm.memory.controller.DemoTicketController;
import com.ebpm.memory.controller.HealthController;
import com.ebpm.memory.controller.PortalChatController;
import com.ebpm.memory.model.MemoryDtos.PushMemoryBundle;
import com.ebpm.memory.model.SessionDtos.PageContextDto;
import com.ebpm.memory.model.SessionDtos.PortalChatRequest;
import com.ebpm.memory.model.SessionDtos.SessionLoadResult;
import com.ebpm.memory.model.SessionDtos.WorkingStateDto;
import com.ebpm.memory.model.UserContext;
import com.ebpm.memory.service.DemoTicketService;
import com.ebpm.memory.service.MemoryService;
import com.ebpm.memory.service.SessionService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M0 隔离基线测试（对应验收矩阵 B01/B02/B05）：
 * 1. 验证默认及 prod 配置不装配 DemoTicketController/DemoTicketService，且默认关闭向量检索；
 * 2. 验证 demo 配置显式装配演示组件，且默认 classpath 不含 data.sql；
 * 3. 验证 EnvironmentModeGuard 拒绝在生产配置中混入演示初始化、调试身份头、非 bearer-mtls 认证或前端密钥覆盖；
 * 4. 验证 UserContextFilter 在 prod 下拒绝 X-User-Id 调试头，在 demo 下支持显式测试映射及内部共享密钥校验；
 * 5. 验证 PortalChatController 在 allowClientOverride=false 时屏蔽前端传入的 API Key/BaseUrl/Model；
 * 6. 验证 HealthController 在空库（未建表）时安全返回 schemaReady=false 与 0 行统计。
 */
class M0EnvironmentIsolationTests {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(
                    IsolatedBeanConfig.class,
                    EnvironmentModeGuard.class,
                    DemoTicketService.class,
                    DemoTicketController.class
            );

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void prodModeExcludesDemoBeansAndRejectsMisconfiguration() {
        contextRunner
                .withPropertyValues(
                        "ebpm.app.mode=prod",
                        "ebpm.demo.enabled=false",
                        "ebpm.auth.mode=bearer-mtls",
                        "ebpm.auth.allow-dev-header=false",
                        "ebpm.auth.jwt-secret=prod-jwt-secret-test",
                        "ebpm.security.encryption-key=prod-aes-secret-test",
                        "agent.python-url=https://agent.internal.local",
                        "ebpm.llm.allow-client-override=false",
                        "ebpm.retrieval.vector-enabled=false",
                        "spring.sql.init.mode=never"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(DemoTicketController.class);
                    assertThat(ctx).doesNotHaveBean(DemoTicketService.class);
                    EbpmProperties props = ctx.getBean(EbpmProperties.class);
                    assertThat(props.isProdMode()).isTrue();
                    assertThat(props.getAuth().isAllowDevHeader()).isFalse();
                    assertThat(props.getRetrieval().isVectorEnabled()).isFalse();
                    ctx.getBean(EnvironmentModeGuard.class).validate();
                });

        MockEnvironment missingSecretsEnv = new MockEnvironment()
                .withProperty("spring.sql.init.mode", "never")
                .withProperty("agent.python-url", "https://agent.internal.local");
        missingSecretsEnv.setActiveProfiles("prod");
        assertThatThrownBy(() -> {
            EbpmProperties props = new EbpmProperties();
            props.getApp().setMode("prod");
            props.getSecurity().setEncryptionKey("enc");
            contextRunner.run(ctx -> new EnvironmentModeGuard(
                    missingSecretsEnv, props,
                    ctx.getBeanProvider(DemoTicketController.class),
                    ctx.getBeanProvider(DemoTicketService.class)
            ).validate());
        }).isInstanceOf(IllegalStateException.class);

        MockEnvironment plainHttpEnv = new MockEnvironment()
                .withProperty("spring.sql.init.mode", "never")
                .withProperty("agent.python-url", "http://localhost:8001");
        plainHttpEnv.setActiveProfiles("prod");
        assertThatThrownBy(() -> {
            EbpmProperties props = new EbpmProperties();
            props.getApp().setMode("prod");
            props.getAuth().setJwtSecret("jwt");
            props.getSecurity().setEncryptionKey("enc");
            contextRunner.run(ctx -> new EnvironmentModeGuard(
                    plainHttpEnv, props,
                    ctx.getBeanProvider(DemoTicketController.class),
                    ctx.getBeanProvider(DemoTicketService.class)
            ).validate());
        }).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> {
            EbpmProperties props = new EbpmProperties();
            props.getApp().setMode("prod");
            props.getDemo().setEnabled(true);
            MockEnvironment env = new MockEnvironment().withProperty("spring.sql.init.mode", "never");
            env.setActiveProfiles("prod");
            contextRunner.run(ctx -> new EnvironmentModeGuard(
                    env, props,
                    ctx.getBeanProvider(DemoTicketController.class),
                    ctx.getBeanProvider(DemoTicketService.class)
            ).validate());
        }).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> {
            EbpmProperties props = new EbpmProperties();
            props.getApp().setMode("prod");
            props.getAuth().setAllowDevHeader(true);
            MockEnvironment env = new MockEnvironment().withProperty("spring.sql.init.mode", "never");
            env.setActiveProfiles("prod");
            contextRunner.run(ctx -> new EnvironmentModeGuard(
                    env, props,
                    ctx.getBeanProvider(DemoTicketController.class),
                    ctx.getBeanProvider(DemoTicketService.class)
            ).validate());
        }).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> {
            EbpmProperties props = new EbpmProperties();
            props.getApp().setMode("prod");
            props.getAuth().setMode("dev-header");
            MockEnvironment env = new MockEnvironment().withProperty("spring.sql.init.mode", "never");
            env.setActiveProfiles("prod");
            contextRunner.run(ctx -> new EnvironmentModeGuard(
                    env, props,
                    ctx.getBeanProvider(DemoTicketController.class),
                    ctx.getBeanProvider(DemoTicketService.class)
            ).validate());
        }).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> {
            EbpmProperties props = new EbpmProperties();
            props.getApp().setMode("prod");
            MockEnvironment env = new MockEnvironment().withProperty("spring.sql.init.mode", "always");
            env.setActiveProfiles("prod");
            contextRunner.run(ctx -> new EnvironmentModeGuard(
                    env, props,
                    ctx.getBeanProvider(DemoTicketController.class),
                    ctx.getBeanProvider(DemoTicketService.class)
            ).validate());
        }).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void demoModeEnablesDemoBeansAndClasspathHasNoAutoDataSql() {
        assertThat(new ClassPathResource("data.sql").exists()).isFalse();
        assertThat(new ClassPathResource("data-demo.sql").exists()).isTrue();

        contextRunner
                .withPropertyValues(
                        "ebpm.app.mode=demo",
                        "ebpm.demo.enabled=true",
                        "ebpm.auth.mode=dev-header",
                        "ebpm.auth.allow-dev-header=true",
                        "ebpm.llm.allow-client-override=false",
                        "spring.sql.init.mode=always"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(DemoTicketController.class);
                    assertThat(ctx).hasSingleBean(DemoTicketService.class);
                    ctx.getBean(EnvironmentModeGuard.class).validate();
                });
    }

    @Test
    void healthControllerHandlesEmptyDatabaseSafely() {
        JdbcTemplate stubJdbc = new JdbcTemplate() {
            @Override
            public void afterPropertiesSet() {}

            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType) {
                if ("SELECT 1".equals(sql)) {
                    return requiredType.cast(1);
                }
                return null;
            }

            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                if (sql.startsWith("SELECT to_regclass")) {
                    return null;
                }
                return null;
            }
        };

        EbpmProperties props = new EbpmProperties();
        props.getApp().setMode("prod");
        Properties buildProps = new Properties();
        buildProps.setProperty("artifact", "java-platform-service");
        buildProps.setProperty("version", "0.0.1-SNAPSHOT");

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withBean(BuildProperties.class, () -> new BuildProperties(buildProps));
        runner.run(ctx -> {
            HealthController controller = new HealthController(stubJdbc, props, ctx.getBeanProvider(BuildProperties.class));
            Map<String, Object> result = controller.health();
            assertThat(result)
                    .containsEntry("status", "UP")
                    .containsEntry("schemaReady", false)
                    .containsEntry("appMode", "PROD")
                    .containsEntry("demoEnabled", false)
                    .containsEntry("authMode", "bearer-mtls")
                    .containsEntry("allowDevHeader", false)
                    .containsEntry("allowClientLlmOverride", false)
                    .containsEntry("vectorEnabled", false)
                    .containsEntry("users", 0)
                    .containsEntry("flows", 0)
                    .containsEntry("tickets", 0);
        });
    }

    @Test
    void portalChatStripsClientLlmOverridesWhenDisabled() throws IOException {
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/agent/chat", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            byte[] resp = "{\"sessionId\":\"s1\",\"answer\":\"ok\",\"workingState\":{\"focusTicketIds\":[],\"activeFilters\":{}},\"rollingSummary\":\"\",\"compressionTriggered\":false,\"trace\":{}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        try {
            SessionService stubSessionService = new SessionService(null, null) {
                @Override
                public SessionLoadResult loadOrCreateSession(String sessionId, String suggestedTitle) {
                    return new SessionLoadResult(
                            "s1", "新对话", new WorkingStateDto(List.of(), Map.of()), "", false, List.of(), List.of()
                    );
                }
            };
            MemoryService stubMemoryService = new MemoryService(null, null) {
                @Override
                public PushMemoryBundle loadPushMemories(String flowId, int maxItems, int maxChars) {
                    return new PushMemoryBundle(List.of(), List.of(), 0, 600);
                }
            };

            EbpmProperties props = new EbpmProperties();
            props.getLlm().setAllowClientOverride(false);

            PortalChatController controller = new PortalChatController(
                    stubSessionService, stubMemoryService, props, "http://127.0.0.1:" + server.getAddress().getPort()
            );
            UserContextHolder.set(new UserContext("t1", "u1", "测试用户", List.of("部门甲")));

            controller.chat(new PortalChatRequest(
                    "s1",
                    "你好",
                    new PageContextDto("chat", "", "", "本月", List.of()),
                    false,
                    "sk-should-not-pass",
                    "https://evil.example/v1",
                    "rogue-model"
            ));

            Map<String, Object> forwarded = new ObjectMapper().readValue(
                    capturedBody.get(), new TypeReference<>() {}
            );
            assertThat(forwarded).containsEntry("message", "你好");
            assertThat(forwarded).doesNotContainKeys("llmApiKey", "llmBaseUrl", "llmModel");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void userContextFilterEnforcesProdAuthAndDevSharedSecret() throws Exception {
        JdbcTemplate stubUserLookup = new JdbcTemplate() {
            @Override
            public void afterPropertiesSet() {}
        };

        // 1. prod 下即使传了 X-User-Id，也必须拦截返回 401，且 /api/demo/users 同样拦截
        EbpmProperties prodProps = new EbpmProperties();
        prodProps.getDemo().setEnabled(false);
        prodProps.getAuth().setAllowDevHeader(false);
        UserContextFilter prodFilter = new UserContextFilter(
                stubUserLookup, prodProps, new BearerTokenVerifier(prodProps, new ObjectMapper())
        );

        MockHttpServletRequest prodReq = new MockHttpServletRequest("GET", "/api/whoami");
        prodReq.addHeader("X-User-Id", "u1");
        MockHttpServletResponse prodRes = new MockHttpServletResponse();
        MockFilterChain prodChain = new MockFilterChain();
        prodFilter.doFilter(prodReq, prodRes, prodChain);
        assertThat(prodRes.getStatus()).isEqualTo(401);
        assertThat(prodChain.getRequest()).isNull();

        MockHttpServletRequest prodDemoUsersReq = new MockHttpServletRequest("GET", "/api/demo/users");
        MockHttpServletResponse prodDemoUsersRes = new MockHttpServletResponse();
        MockFilterChain prodDemoUsersChain = new MockFilterChain();
        prodFilter.doFilter(prodDemoUsersReq, prodDemoUsersRes, prodDemoUsersChain);
        assertThat(prodDemoUsersRes.getStatus()).isEqualTo(401);
        assertThat(prodDemoUsersChain.getRequest()).isNull();

        // 2. demo 下显式启用 allowDevHeader=true 且配置内部共享密钥时，/internal/** 校验共享密钥
        EbpmProperties demoProps = new EbpmProperties();
        demoProps.getApp().setMode("demo");
        demoProps.getDemo().setEnabled(true);
        demoProps.getAuth().setMode("dev-header");
        demoProps.getAuth().setAllowDevHeader(true);
        demoProps.getAuth().setInternalSharedSecret("test-shared-secret");

        UserContextFilter demoFilter = new UserContextFilter(new JdbcTemplate() {
            @Override
            public void afterPropertiesSet() {}
        }, demoProps, new BearerTokenVerifier(demoProps, new ObjectMapper()));

        MockHttpServletRequest demoUsersReq = new MockHttpServletRequest("GET", "/api/demo/users");
        MockHttpServletResponse demoUsersRes = new MockHttpServletResponse();
        MockFilterChain demoUsersChain = new MockFilterChain();
        demoFilter.doFilter(demoUsersReq, demoUsersRes, demoUsersChain);
        assertThat(demoUsersChain.getRequest()).isSameAs(demoUsersReq);

        MockHttpServletRequest internalBadReq = new MockHttpServletRequest("GET", "/internal/biz/flows");
        internalBadReq.addHeader("X-User-Id", "u1");
        internalBadReq.addHeader("X-Internal-Secret", "wrong-secret");
        MockHttpServletResponse internalBadRes = new MockHttpServletResponse();
        MockFilterChain internalBadChain = new MockFilterChain();
        demoFilter.doFilter(internalBadReq, internalBadRes, internalBadChain);
        assertThat(internalBadRes.getStatus()).isEqualTo(401);
        assertThat(internalBadChain.getRequest()).isNull();
    }

    @Configuration
    @EnableConfigurationProperties(EbpmProperties.class)
    static class IsolatedBeanConfig {
        @Bean
        JdbcTemplate jdbcTemplate() {
            return new JdbcTemplate() {
                @Override
                public void afterPropertiesSet() {}
            };
        }
    }
}
