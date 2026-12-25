package com.ltx.rag.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ltx.rag.common.QueryPreprocessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 可插拔向量化引擎：
 * - 默认（local 或未开启远程语义向量时）：本地 384 维确定性词袋哈希向量（零依赖、毫秒级）；
 * - 开启 rag.llm.embedding-enabled=true 且配置 API Key 时：调用 OpenAI 兼容 /embeddings 接口
 *   （支持 Matryoshka dimensions=384 对齐 pgvector vector(384) 列），网络/超时失败自动降级本地向量。
 */
@Component
public class EmbeddingClient {
    private static final Logger log = LoggerFactory.getLogger(EmbeddingClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final boolean remoteEnabled;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int dimensions;
    private final HttpClient http;

    public EmbeddingClient() {
        this(false, "https://api.openai.com/v1", "", "text-embedding-3-small", HashEmbedding.DIM, 15);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public EmbeddingClient(
            @Value("${rag.llm.embedding-enabled:false}") boolean remoteEnabled,
            @Value("${rag.llm.embedding-base-url:${rag.llm.base-url:https://api.openai.com/v1}}") String baseUrl,
            @Value("${rag.llm.embedding-api-key:${rag.llm.api-key:}}") String apiKey,
            @Value("${rag.llm.embedding-model:text-embedding-3-small}") String model,
            @Value("${rag.llm.embedding-dim:384}") int dimensions,
            @Value("${rag.llm.timeout-seconds:15}") int timeoutSeconds) {
        this.remoteEnabled = remoteEnabled && apiKey != null && !apiKey.isBlank();
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model;
        this.dimensions = dimensions > 0 ? dimensions : HashEmbedding.DIM;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(Math.max(timeoutSeconds, 3), 15)))
                .build();
    }

    public boolean isRemoteEnabled() { return remoteEnabled; }

    public String mode() { return remoteEnabled ? "openai-compatible:" + model : "hash-384"; }

    /** 文档分块向量化。 */
    public float[] embedDocument(String normalizedText) {
        if (remoteEnabled) {
            float[] remote = callRemote(normalizedText);
            if (remote != null) return remote;
        }
        return HashEmbedding.embed(normalizedText);
    }

    /** 查询向量化（远程模式直接语义编码原问句，本地模式走带权词袋哈希）。 */
    public float[] embedQuery(String rawQuery, Map<String, Double> tokenWeights) {
        if (remoteEnabled && rawQuery != null && !rawQuery.isBlank()) {
            float[] remote = callRemote(QueryPreprocessor.normalize(rawQuery));
            if (remote != null) return remote;
        }
        return HashEmbedding.embedWeighted(tokenWeights);
    }

    private float[] callRemote(String text) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", model);
            payload.put("input", text.length() > 4000 ? text.substring(0, 4000) : text);
            payload.put("dimensions", dimensions);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/embeddings"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload)))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.warn("远程 Embedding 接口返回 HTTP {}，降级本地哈希向量", resp.statusCode());
                return null;
            }
            JsonNode arr = MAPPER.readTree(resp.body()).path("data").path(0).path("embedding");
            if (!arr.isArray() || arr.size() != dimensions) {
                log.warn("远程 Embedding 维度 {} 与期望 {} 不一致，降级本地哈希向量", arr.size(), dimensions);
                return null;
            }
            float[] v = new float[dimensions];
            double norm = 0;
            for (int i = 0; i < dimensions; i++) {
                v[i] = (float) arr.get(i).asDouble();
                norm += (double) v[i] * v[i];
            }
            norm = Math.sqrt(norm);
            if (norm > 0) for (int i = 0; i < dimensions; i++) v[i] /= (float) norm;
            return v;
        } catch (Exception e) {
            log.warn("远程 Embedding 调用失败，降级本地哈希向量: {}", e.getMessage());
            return null;
        }
    }
}
