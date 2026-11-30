package com.traceguard.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.SocketTimeoutException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class GeminiRecommendationClientTest {
    private static final String MODEL = "gemini-3.8-flash";
    private static final String OUTPUT = "{\"recommendations\":[{\"findingIndex\":0,\"recommendedPriority\":\"HIGH\","
            + "\"explanation\":\"A required value is missing.\",\"likelyCauses\":[\"An upstream import omitted it.\"],"
            + "\"businessImpact\":\"Dependent operations may lack this value.\",\"recommendedActions\":[{"
            + "\"title\":\"Inspect the source\",\"description\":\"Review the feed.\","
            + "\"suggestedApproach\":\"Compare source and target counts.\",\"illustrativeSql\":\"\",\"riskLevel\":\"LOW\"}],"
            + "\"risks\":[\"Changing data may affect downstream jobs.\"],\"verificationSteps\":[\"Rerun the integrity scan.\"],\"confidence\":0.7}]}";

    @Test
    void sendsOnlyNormalizedFactsAndAcceptsStructuredResponse() {
        var fixture = fixture();
        fixture.server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL + ":generateContent"))
                .andExpect(header("x-goog-api-key", "test-key"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("raw-customer-value"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("jdbc:mysql"))))
                .andRespond(withSuccess(envelope(OUTPUT), MediaType.APPLICATION_JSON));

        List<RecommendationContent> response = fixture.client.generate(List.of(finding()));

        assertEquals(1, response.size());
        assertEquals("HIGH", response.get(0).recommendedPriority());
        fixture.server.verify();
    }

    @Test
    void rejectsMalformedJson() {
        var fixture = fixture();
        fixture.server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL + ":generateContent"))
                .andRespond(withSuccess(envelope("not-json"), MediaType.APPLICATION_JSON));
        GeminiProviderException error = assertThrows(GeminiProviderException.class,
                () -> fixture.client.generate(List.of(finding())));
        assertEquals("INVALID_PROVIDER_RESPONSE", error.code());
    }

    @Test
    void rejectsMissingRequiredFields() {
        var fixture = fixture();
        fixture.server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL + ":generateContent"))
                .andRespond(withSuccess(envelope("{\"recommendations\":[{\"recommendedPriority\":\"HIGH\"}]}"), MediaType.APPLICATION_JSON));
        GeminiProviderException error = assertThrows(GeminiProviderException.class,
                () -> fixture.client.generate(List.of(finding())));
        assertEquals("INVALID_PROVIDER_RESPONSE", error.code());
    }

    @Test
    void rejectsOutOfOrderFindingAssociation() {
        var fixture = fixture();
        String reordered = OUTPUT.replace("\"findingIndex\":0", "\"findingIndex\":1");
        fixture.server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL + ":generateContent"))
                .andRespond(withSuccess(envelope(reordered), MediaType.APPLICATION_JSON));
        GeminiProviderException error = assertThrows(GeminiProviderException.class,
                () -> fixture.client.generate(List.of(finding())));
        assertEquals("INVALID_PROVIDER_RESPONSE", error.code());
    }

    @Test
    void rejectsOversizedProviderResponse() {
        var fixture = fixture();
        fixture.server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL + ":generateContent"))
                .andRespond(withSuccess("x".repeat(256 * 1024 + 1), MediaType.APPLICATION_JSON));
        GeminiProviderException error = assertThrows(GeminiProviderException.class,
                () -> fixture.client.generate(List.of(finding())));
        assertEquals("RESPONSE_TOO_LARGE", error.code());
    }

    @Test
    void filtersSensitiveTargetIdentifiersInTheSerializedGeminiRequest() {
        var fixture = fixture();
        fixture.server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL + ":generateContent"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("line_items")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("order_id")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("redacted_related_table")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("redacted_related_column")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("redacted_database")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("redacted_constraint")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("description_withheld")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("sensitive.person@example.test"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("4155552671"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("sk_live_"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("password_hash"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("refresh_token"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("test-key"))))
                .andRespond(withSuccess(envelope(OUTPUT), MediaType.APPLICATION_JSON));

        NormalizedFinding synthetic = new NormalizedFinding("ORPHAN_RECORD", "orphan-foreign-key",
                "Sensitive token: abcdefghijklmnopqrstuvwxyz123456", "HIGH", "line_items", "order_id",
                "customer_sensitive.person@example.test", "phone_+14155552671", 2, 100,
                java.util.Map.of("parentDatabase", "prod_5558675309", "relationshipName", "refresh_token_access",
                        "columnMappings", List.of(java.util.Map.of("ordinalPosition", 1,
                                "columnName", "order_id", "referencedColumn", "password_hash"))),
                List.of("sk_live_123456789012345678901234"));

        List<RecommendationContent> response = fixture.client.generate(List.of(synthetic));

        assertEquals(1, response.size());
        fixture.server.verify();
    }

    @Test
    void mapsTimeoutWithoutExposingProviderDetails() {
        var fixture = fixture();
        fixture.server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL + ":generateContent"))
                .andRespond(withException(new SocketTimeoutException("private timeout detail")));
        GeminiProviderException error = assertThrows(GeminiProviderException.class,
                () -> fixture.client.generate(List.of(finding())));
        assertEquals("TIMEOUT", error.code());
        org.junit.jupiter.api.Assertions.assertFalse(error.getMessage().contains("private timeout detail"));
    }

    @Test
    void mapsProviderFailureWithoutExposingResponseBody() {
        var fixture = fixture();
        fixture.server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL + ":generateContent"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).body("provider-secret-detail"));
        GeminiProviderException error = assertThrows(GeminiProviderException.class,
                () -> fixture.client.generate(List.of(finding())));
        assertEquals("PROVIDER_UNAVAILABLE", error.code());
        org.junit.jupiter.api.Assertions.assertFalse(error.getMessage().contains("provider-secret-detail"));
    }

    @Test
    void mapsRateLimitWithoutRetrying() {
        var fixture = fixture();
        fixture.server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/" + MODEL + ":generateContent"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("rate-limit detail"));
        GeminiProviderException error = assertThrows(GeminiProviderException.class,
                () -> fixture.client.generate(List.of(finding())));
        assertEquals("RATE_LIMITED", error.code());
        fixture.server.verify();
    }

    private static Fixture fixture() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GeminiProperties properties = new GeminiProperties();
        properties.setApiKey("test-key");
        properties.setModel(MODEL);
        return new Fixture(new GeminiRecommendationClient(builder.build(), properties, new ObjectMapper()), server);
    }

    private static String envelope(String content) {
        try { return new ObjectMapper().writeValueAsString(java.util.Map.of("candidates", List.of(java.util.Map.of(
                "content", java.util.Map.of("parts", List.of(java.util.Map.of("text", content))))))); }
        catch (Exception failure) { throw new AssertionError(failure); }
    }

    private static NormalizedFinding finding() {
        return new NormalizedFinding("NULL_VALUE", "required-columns", "A required value is missing.", "HIGH",
                "orders", "customer_id", null, null, 3, 80, java.util.Map.of(), List.of());
    }

    private record Fixture(GeminiRecommendationClient client, MockRestServiceServer server) {}
}
