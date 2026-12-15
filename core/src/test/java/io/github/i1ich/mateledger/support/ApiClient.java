package io.github.i1ich.mateledger.support;

import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * Thin HTTP client for tests: real requests against the running app, any status code accepted.
 * Every response must be one that api/openapi.yaml allows ({@link Contract}).
 */
public final class ApiClient {

    private final RestClient http;

    public ApiClient(int port) {
        this.http = RestClient.builder().baseUrl("http://localhost:" + port).build();
    }

    public record Response(int status, JsonNode body) {

        public String str(String field) {
            JsonNode node = body.get(field);
            return node == null || node.isNull() ? null : node.asString();
        }

        public long num(String field) {
            return body.get(field).asLong();
        }

        public String code() {
            return str("code");
        }
    }

    /** POST with a fresh Idempotency-Key. {@code apiKey} may be null to send no credentials. */
    public Response post(String path, String apiKey, Map<String, ?> body) {
        return post(path, apiKey, UUID.randomUUID().toString(), body);
    }

    public Response post(String path, String apiKey, String idempotencyKey, Map<String, ?> body) {
        var request = http.post().uri(path).accept(MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON);
        if (apiKey != null) {
            request.header("Authorization", "Bearer " + apiKey);
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return request.exchange((req, res) -> checked("POST", path,
                new Response(res.getStatusCode().value(), res.bodyTo(JsonNode.class))));
    }

    public Response get(String path, String apiKey) {
        var request = http.get().uri(path).accept(MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON);
        if (apiKey != null) {
            request.header("Authorization", "Bearer " + apiKey);
        }
        return request.exchange((req, res) -> checked("GET", path,
                new Response(res.getStatusCode().value(), res.bodyTo(JsonNode.class))));
    }

    private static Response checked(String method, String path, Response response) {
        Contract.checkResponse(method, path, response.status(), response.body());
        return response;
    }
}
