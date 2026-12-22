package com.ebpm.memory.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 平台环境模式、认证边界、加密、V2 调度与 M5 可选检索配置（对应 ebpm.* 前缀）。
 */
@ConfigurationProperties(prefix = "ebpm")
public class EbpmProperties {

    private App app = new App();
    private Demo demo = new Demo();
    private Auth auth = new Auth();
    private Llm llm = new Llm();
    private Retrieval retrieval = new Retrieval();
    private V2 v2 = new V2();
    private Security security = new Security();
    private PrivateMode privateMode = new PrivateMode();

    public App getApp() { return app; }
    public void setApp(App app) { this.app = app; }
    public Demo getDemo() { return demo; }
    public void setDemo(Demo demo) { this.demo = demo; }
    public Auth getAuth() { return auth; }
    public void setAuth(Auth auth) { this.auth = auth; }
    public Llm getLlm() { return llm; }
    public void setLlm(Llm llm) { this.llm = llm; }
    public Retrieval getRetrieval() { return retrieval; }
    public void setRetrieval(Retrieval retrieval) { this.retrieval = retrieval; }
    public V2 getV2() { return v2; }
    public void setV2(V2 v2) { this.v2 = v2; }
    public Security getSecurity() { return security; }
    public void setSecurity(Security security) { this.security = security; }
    public PrivateMode getPrivateMode() { return privateMode; }
    public void setPrivateMode(PrivateMode privateMode) { this.privateMode = privateMode; }

    public boolean isProdMode() {
        return !"demo".equalsIgnoreCase(app.getMode());
    }

    public static class App {
        private String mode = "prod";
        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
    }

    public static class Demo {
        private boolean enabled = false;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }

    public static class Auth {
        private String mode = "bearer-mtls";
        private boolean allowDevHeader = false;
        private String internalSharedSecret = "";
        private String mtlsProxyToken = "";
        private String jwtSecret = "";

        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        public boolean isAllowDevHeader() { return allowDevHeader; }
        public void setAllowDevHeader(boolean allowDevHeader) { this.allowDevHeader = allowDevHeader; }
        public String getInternalSharedSecret() { return internalSharedSecret; }
        public void setInternalSharedSecret(String internalSharedSecret) { this.internalSharedSecret = internalSharedSecret; }
        public String getMtlsProxyToken() { return mtlsProxyToken; }
        public void setMtlsProxyToken(String mtlsProxyToken) { this.mtlsProxyToken = mtlsProxyToken; }
        public String getJwtSecret() { return jwtSecret; }
        public void setJwtSecret(String jwtSecret) { this.jwtSecret = jwtSecret; }
    }

    public static class Llm {
        private boolean allowClientOverride = false;
        public boolean isAllowClientOverride() { return allowClientOverride; }
        public void setAllowClientOverride(boolean allowClientOverride) { this.allowClientOverride = allowClientOverride; }
    }

    public static class Retrieval {
        private boolean vectorEnabled = false;
        public boolean isVectorEnabled() { return vectorEnabled; }
        public void setVectorEnabled(boolean vectorEnabled) { this.vectorEnabled = vectorEnabled; }
    }

    public static class V2 {
        private boolean enabled = true;
        private Schema schema = new Schema();
        private Worker worker = new Worker();
        private String pythonProfile = "approved-default";
        private int inputTokenLimit = 6656;
        private int pushTokenLimit = 600;
        private int turnBudgetSeconds = 45;
        private int stepTimeoutSeconds = 12;
        private int bizTimeoutSeconds = 3;
        private int leaseSeconds = 20;
        private int rollingSummaryTriggerMessages = 8;
        private boolean acceptNewWrites = true;
        private String pricingVersion = "v2-default-2026";
        private double pricePer1kTokensUsd = 0.002;
        private int userRequestsPerMinute = 60;
        private int tenantRequestsPerMinute = 300;
        private int userMaxActiveTurns = 5;
        private int tenantMaxActiveTurns = 30;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public Schema getSchema() { return schema; }
        public void setSchema(Schema schema) { this.schema = schema; }
        public Worker getWorker() { return worker; }
        public void setWorker(Worker worker) { this.worker = worker; }
        public String getPythonProfile() { return pythonProfile; }
        public void setPythonProfile(String pythonProfile) { this.pythonProfile = pythonProfile; }
        public int getInputTokenLimit() { return inputTokenLimit; }
        public void setInputTokenLimit(int inputTokenLimit) { this.inputTokenLimit = inputTokenLimit; }
        public int getPushTokenLimit() { return pushTokenLimit; }
        public void setPushTokenLimit(int pushTokenLimit) { this.pushTokenLimit = pushTokenLimit; }
        public int getTurnBudgetSeconds() { return turnBudgetSeconds; }
        public void setTurnBudgetSeconds(int turnBudgetSeconds) { this.turnBudgetSeconds = turnBudgetSeconds; }
        public int getStepTimeoutSeconds() { return stepTimeoutSeconds; }
        public void setStepTimeoutSeconds(int stepTimeoutSeconds) { this.stepTimeoutSeconds = stepTimeoutSeconds; }
        public int getBizTimeoutSeconds() { return bizTimeoutSeconds; }
        public void setBizTimeoutSeconds(int bizTimeoutSeconds) { this.bizTimeoutSeconds = bizTimeoutSeconds; }
        public int getLeaseSeconds() { return leaseSeconds; }
        public void setLeaseSeconds(int leaseSeconds) { this.leaseSeconds = leaseSeconds; }
        public int getRollingSummaryTriggerMessages() { return rollingSummaryTriggerMessages; }
        public void setRollingSummaryTriggerMessages(int rollingSummaryTriggerMessages) { this.rollingSummaryTriggerMessages = rollingSummaryTriggerMessages; }
        public boolean isAcceptNewWrites() { return acceptNewWrites; }
        public void setAcceptNewWrites(boolean acceptNewWrites) { this.acceptNewWrites = acceptNewWrites; }
        public String getPricingVersion() { return pricingVersion; }
        public void setPricingVersion(String pricingVersion) { this.pricingVersion = pricingVersion; }
        public double getPricePer1kTokensUsd() { return pricePer1kTokensUsd; }
        public void setPricePer1kTokensUsd(double pricePer1kTokensUsd) { this.pricePer1kTokensUsd = pricePer1kTokensUsd; }
        public int getUserRequestsPerMinute() { return userRequestsPerMinute; }
        public void setUserRequestsPerMinute(int userRequestsPerMinute) { this.userRequestsPerMinute = userRequestsPerMinute; }
        public int getTenantRequestsPerMinute() { return tenantRequestsPerMinute; }
        public void setTenantRequestsPerMinute(int tenantRequestsPerMinute) { this.tenantRequestsPerMinute = tenantRequestsPerMinute; }
        public int getUserMaxActiveTurns() { return userMaxActiveTurns; }
        public void setUserMaxActiveTurns(int userMaxActiveTurns) { this.userMaxActiveTurns = userMaxActiveTurns; }
        public int getTenantMaxActiveTurns() { return tenantMaxActiveTurns; }
        public void setTenantMaxActiveTurns(int tenantMaxActiveTurns) { this.tenantMaxActiveTurns = tenantMaxActiveTurns; }

        public static class Schema {
            private boolean autoMigrate = false;
            public boolean isAutoMigrate() { return autoMigrate; }
            public void setAutoMigrate(boolean autoMigrate) { this.autoMigrate = autoMigrate; }
        }

        public static class Worker {
            private boolean enabled = true;
            public boolean isEnabled() { return enabled; }
            public void setEnabled(boolean enabled) { this.enabled = enabled; }
        }
    }

    public static class Security {
        private String encryptionKey = "";
        public String getEncryptionKey() { return encryptionKey; }
        public void setEncryptionKey(String encryptionKey) { this.encryptionKey = encryptionKey; }
    }

    public static class PrivateMode {
        private boolean enabled = false;
        private boolean bizZeroRetentionVerified = false;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isBizZeroRetentionVerified() { return bizZeroRetentionVerified; }
        public void setBizZeroRetentionVerified(boolean bizZeroRetentionVerified) { this.bizZeroRetentionVerified = bizZeroRetentionVerified; }
    }
}
