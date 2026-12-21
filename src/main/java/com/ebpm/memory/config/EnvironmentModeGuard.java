package com.ebpm.memory.config;

import com.ebpm.memory.controller.DemoTicketController;
import com.ebpm.memory.service.DemoTicketService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * 启动期环境隔离守门员：防止生产环境混入演示配置、样例初始化、调试身份头或前端密钥覆盖。
 */
@Component
public class EnvironmentModeGuard implements ApplicationRunner {

    private final Environment environment;
    private final EbpmProperties properties;
    private final ObjectProvider<DemoTicketController> demoControllerProvider;
    private final ObjectProvider<DemoTicketService> demoServiceProvider;

    public EnvironmentModeGuard(
            Environment environment,
            EbpmProperties properties,
            ObjectProvider<DemoTicketController> demoControllerProvider,
            ObjectProvider<DemoTicketService> demoServiceProvider) {
        this.environment = environment;
        this.properties = properties;
        this.demoControllerProvider = demoControllerProvider;
        this.demoServiceProvider = demoServiceProvider;
    }

    @Override
    public void run(ApplicationArguments args) {
        validate();
    }

    public void validate() {
        List<String> activeProfiles = Arrays.stream(environment.getActiveProfiles())
                .map(String::toLowerCase)
                .toList();
        boolean hasProdProfile = activeProfiles.contains("prod");
        boolean hasDemoProfile = activeProfiles.contains("demo");

        if (hasProdProfile && hasDemoProfile) {
            throw new IllegalStateException("禁止同时激活 prod 与 demo 配置环境");
        }

        boolean prodMode = hasProdProfile || properties.isProdMode();
        if (prodMode) {
            if (properties.getDemo().isEnabled()) {
                throw new IllegalStateException("生产配置禁止启用 ebpm.demo.enabled=true");
            }
            if (properties.getLlm().isAllowClientOverride()) {
                throw new IllegalStateException("生产配置禁止启用 ebpm.llm.allow-client-override=true");
            }
            if (properties.getAuth().isAllowDevHeader()) {
                throw new IllegalStateException("生产配置禁止启用调试身份头 ebpm.auth.allow-dev-header=true");
            }
            if (!"bearer-mtls".equalsIgnoreCase(properties.getAuth().getMode())) {
                throw new IllegalStateException("生产配置认证模式必须为 bearer-mtls，当前为: " + properties.getAuth().getMode());
            }
            String sqlInitMode = environment.getProperty("spring.sql.init.mode", "never");
            if (!"never".equalsIgnoreCase(sqlInitMode)) {
                throw new IllegalStateException("生产配置禁止启用 spring.sql.init.mode=" + sqlInitMode);
            }
            if ("true".equalsIgnoreCase(environment.getProperty("ebpm.legacy-v1.enabled", "false"))) {
                throw new IllegalStateException("生产配置禁止启用旧版 V1 接口 ebpm.legacy-v1.enabled=true");
            }
            if (properties.getAuth().getJwtSecret() == null || properties.getAuth().getJwtSecret().isBlank()) {
                throw new IllegalStateException("生产配置必须配置非空 Bearer 验签密钥 ebpm.auth.jwt-secret");
            }
            if (properties.getSecurity().getEncryptionKey() == null || properties.getSecurity().getEncryptionKey().isBlank()) {
                throw new IllegalStateException("生产配置必须配置非空数据加密密钥 ebpm.security.encryption-key");
            }
            String pythonUrl = environment.getProperty("agent.python-url", "");
            String mtlsProxyToken = properties.getAuth().getMtlsProxyToken();
            boolean httpsUpstream = pythonUrl.toLowerCase().startsWith("https://");
            boolean trustedProxyConfigured = mtlsProxyToken != null && !mtlsProxyToken.isBlank();
            if (!httpsUpstream && !trustedProxyConfigured) {
                throw new IllegalStateException("生产环境访问推理服务必须启用 https:// 或配置 mTLS 可信代理凭据");
            }
            if (properties.getPrivateMode().isEnabled() && !properties.getPrivateMode().isBizZeroRetentionVerified()) {
                throw new IllegalStateException("未确认业务数据源零留存策略前禁止开启 PRIVATE 模式");
            }
            if (demoControllerProvider.getIfAvailable() != null || demoServiceProvider.getIfAvailable() != null) {
                throw new IllegalStateException("生产环境检测到演示写入口 Bean 被意外装配");
            }
        }
    }
}
