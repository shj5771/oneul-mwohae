package com.oneulmwohae.source.myrealtrip;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * MCP Streamable HTTP 의 tools/call 만 쓰는 최소 클라이언트.
 * 서버가 세션 없이 tools/call 을 받아줘서 initialize 는 생략한다.
 */
class HttpMcpClient implements McpClient {

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private final RestClient restClient;
    private final MyRealTripProperties properties;
    private final AtomicLong requestId = new AtomicLong();

    HttpMcpClient(MyRealTripProperties properties) {
        this.properties = properties;
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(properties.timeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(properties.timeout());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public String callTool(String name, Map<String, Object> arguments) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("jsonrpc", "2.0");
        request.put("id", requestId.incrementAndGet());
        request.put("method", "tools/call");
        request.put("params", Map.of("name", name, "arguments", arguments));

        String body;
        try {
            body = restClient.post()
                    .uri(properties.mcpUrl())
                    .header("Authorization", "Bearer " + properties.apiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                    .body(MAPPER.writeValueAsString(request))
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 429) {
                throw rateLimited(e.getResponseBodyAsString());
            }
            throw new McpException(name + " HTTP " + e.getStatusCode().value());
        } catch (RestClientException e) {
            throw new McpException(name + " 호출 실패: " + e.getMostSpecificCause().getClass().getSimpleName());
        }
        return extractText(name, body);
    }

    /** 응답(JSON 또는 SSE)에서 도구 결과 텍스트를 꺼낸다. */
    static String extractText(String toolName, String body) {
        if (body == null || body.isBlank()) {
            throw new McpException(toolName + " 응답이 비어 있음");
        }
        String json = body.stripLeading().startsWith("{") ? body : lastSseData(body);
        JsonNode root = MAPPER.readTree(json);
        if ("RATE_LIMITED".equals(root.path("code").asString(""))) {
            throw rateLimited(json);
        }
        if (root.has("error")) {
            JsonNode error = root.path("error");
            String msg = error.isObject() ? error.path("message").asString("") : error.asString("");
            throw new McpException(toolName + " 오류: " + msg);
        }
        JsonNode result = root.path("result");
        String text = result.path("content").path(0).path("text").asString(null);
        if (text == null) {
            throw new McpException(toolName + " 결과에 텍스트가 없음");
        }
        if (result.path("isError").asBoolean(false)) {
            throw new McpException(toolName + " 도구 오류: " + text.substring(0, Math.min(200, text.length())));
        }
        return text;
    }

    private static String lastSseData(String body) {
        String data = null;
        for (String line : body.split("\\R")) {
            if (line.startsWith("data:")) {
                data = line.substring(5).strip();
            }
        }
        if (data == null) {
            throw new McpException("JSON 도 SSE 도 아닌 응답");
        }
        return data;
    }

    private static RateLimitedException rateLimited(String body) {
        long seconds = 60;
        try {
            seconds = MAPPER.readTree(body).path("retryAfter").asLong(60);
        } catch (RuntimeException ignored) {
            // 본문이 JSON 이 아니면 기본값
        }
        return new RateLimitedException(Duration.ofSeconds(Math.max(1, seconds)));
    }
}
