package com.ebpm.memory.v2.service;

import com.ebpm.memory.config.EbpmProperties;
import com.ebpm.memory.v2.model.V2Dtos.StepRequestDto;
import com.ebpm.memory.v2.model.V2Dtos.StepResponseDto;
import com.ebpm.memory.v2.model.V2Dtos.SummaryRequestDto;
import com.ebpm.memory.v2.model.V2Dtos.SummaryResponseDto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.SocketTimeoutException;
import java.time.Duration;

/**
 * 调用 Python POST /internal/v2/steps 的客户端（单向调用，不包含任何写回逻辑）。
 */
@Service
public class PythonStepClient implements StepPlannerClient, SummaryClient {

    private final RestClient restClient;
    private final String pythonBaseUrl;
    private final EbpmProperties properties;
    private final V2OperationalService operationalService;

    public PythonStepClient(
            EbpmProperties properties,
            @Value("${agent.python-url:http://localhost:8001}") String pythonBaseUrl) {
        this(properties, pythonBaseUrl, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PythonStepClient(
            EbpmProperties properties,
            @Value("${agent.python-url:http://localhost:8001}") String pythonBaseUrl,
            @org.springframework.beans.factory.annotation.Autowired(required = false) V2OperationalService operationalService) {
        this.properties = properties;
        this.pythonBaseUrl = pythonBaseUrl.replaceAll("/+$", "");
        this.operationalService = operationalService;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(Math.max(5, properties.getV2().getStepTimeoutSeconds() + 2)));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public StepResponseDto decideStep(StepRequestDto request) {
        long startedAt = System.nanoTime();
        boolean ok = false;
        try {
            StepResponseDto resp = authorizedPost("/internal/v2/steps", request, StepResponseDto.class);
            if (resp == null || resp.decision() == null) {
                throw new StepCallException("INVALID_DECISION", "模型未返回有效步骤决策", true, null);
            }
            if (!request.requestRef().equals(resp.requestRef())) {
                throw new StepCallException("PROTOCOL_MISMATCH", "内部步骤响应 requestRef 不匹配", false, null);
            }
            ok = true;
            return resp;
        } catch (HttpClientErrorException ex) {
            if (ex.getStatusCode().value() == 422 && ex.getResponseBodyAsString().contains("CONTEXT_LIMIT")) {
                throw new StepCallException("CONTEXT_LIMIT", "对话上下文超出模型容量上限，请新开会话或精简输入", false, ex);
            }
            throw new StepCallException("STEP_REJECTED", "步骤协议校验失败", false, ex);
        } catch (ResourceAccessException ex) {
            boolean timeout = ex.getCause() instanceof SocketTimeoutException;
            throw new StepCallException(
                    timeout ? "MODEL_TIMEOUT" : "MODEL_UNAVAILABLE",
                    timeout ? "模型规划超时" : "模型规划服务不可达",
                    true,
                    ex
            );
        } catch (RestClientResponseException ex) {
            int code = ex.getStatusCode().value();
            boolean retryable = code >= 500 || code == 429;
            throw new StepCallException(
                    code == 504 ? "MODEL_TIMEOUT" : "MODEL_UNAVAILABLE",
                    "模型规划服务暂时不可用",
                    retryable,
                    ex
            );
        } finally {
            if (operationalService != null) {
                operationalService.recordPythonCall(ok, (System.nanoTime() - startedAt) / 1_000_000L);
            }
        }
    }

    @Override
    public SummaryResponseDto summarize(SummaryRequestDto request) {
        long startedAt = System.nanoTime();
        boolean ok = false;
        try {
            SummaryResponseDto resp = authorizedPost("/internal/v2/summaries", request, SummaryResponseDto.class);
            if (resp == null || resp.summary() == null || resp.summary().isBlank()) {
                throw new StepCallException("INVALID_DECISION", "摘要服务未返回有效摘要", true, null);
            }
            if (!request.requestRef().equals(resp.requestRef())) {
                throw new StepCallException("PROTOCOL_MISMATCH", "内部摘要响应 requestRef 不匹配", false, null);
            }
            ok = true;
            return resp;
        } catch (HttpClientErrorException ex) {
            if (ex.getStatusCode().value() == 422 && ex.getResponseBodyAsString().contains("CONTEXT_LIMIT")) {
                throw new StepCallException("CONTEXT_LIMIT", "待摘要上下文超出模型容量上限", false, ex);
            }
            throw new StepCallException("STEP_REJECTED", "摘要协议校验失败", false, ex);
        } catch (ResourceAccessException ex) {
            boolean timeout = ex.getCause() instanceof SocketTimeoutException;
            throw new StepCallException(
                    timeout ? "MODEL_TIMEOUT" : "MODEL_UNAVAILABLE",
                    timeout ? "摘要生成超时" : "摘要服务不可达",
                    true,
                    ex
            );
        } catch (RestClientResponseException ex) {
            int code = ex.getStatusCode().value();
            boolean retryable = code >= 500 || code == 429;
            throw new StepCallException(
                    code == 504 ? "MODEL_TIMEOUT" : "MODEL_UNAVAILABLE",
                    "摘要服务暂时不可用",
                    retryable,
                    ex
            );
        } finally {
            if (operationalService != null) {
                operationalService.recordPythonCall(ok, (System.nanoTime() - startedAt) / 1_000_000L);
            }
        }
    }

    private <T> T authorizedPost(String path, Object body, Class<T> responseType) {
        String proxyToken = properties.getAuth().getMtlsProxyToken();
        if (properties.isProdMode()
                && !pythonBaseUrl.toLowerCase().startsWith("https://")
                && (proxyToken == null || proxyToken.isBlank())) {
            throw new StepCallException("UNAUTHORIZED", "生产环境访问推理服务必须启用 HTTPS 或 mTLS 代理凭据", false, null);
        }

        RestClient.RequestBodySpec spec = restClient.post()
                .uri(pythonBaseUrl + path)
                .contentType(MediaType.APPLICATION_JSON);

        if (proxyToken != null && !proxyToken.isBlank()) {
            spec = spec.header("X-Proxy-MTLS-Token", proxyToken);
        }
        if (!properties.isProdMode()) {
            String secret = properties.getAuth().getInternalSharedSecret();
            if (secret != null && !secret.isBlank()) {
                spec = spec.header("X-Internal-Secret", secret);
            }
        }
        return spec.body(body).retrieve().body(responseType);
    }
}
