package io.tillweave.reports;

import io.tillweave.reports.InquiryEvidence.Tool;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
class AgentClient {
    static final String MODEL = "gpt-5.4-mini-2026-03-17";
    record Exchange(String call, Tool tool, int position, Map<String,String> facts) {}
    record Step(String question, int stores, List<InquiryAnswers.Use> required, Map<String,String> initial, List<Exchange> history) {}
    enum Check { stock_log, refund_records, orders, observe, none }
    record Reply(String model, int inputTokens, int outputTokens, int cachedTokens, String call,
                 Tool tool, Integer position, Check check, List<String> refs) {}
    static class Failure extends RuntimeException {
        final String reason;
        Failure(String reason) { this.reason=reason; }
    }

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(3)).build();
    private final JsonMapper json;
    private final String url;
    private final String token;

    AgentClient(JsonMapper json, @Value("${TW_AGENT_URL:}") String url,
                @Value("${TW_AGENT_TOKEN:}") String token, @Value("${TW_AGENT_TOKEN_FILE:}") String file)
            throws IOException {
        this.json = json;
        this.url = url;
        this.token = file.isBlank() ? token : Files.readString(Path.of(file)).strip();
    }

    boolean enabled() { return !url.isBlank() && !token.isBlank(); }

    Reply step(Step step, long remaining) {
        var nonce = UUID.randomUUID().toString();
        var request = HttpRequest.newBuilder(URI.create(url+"/step")).timeout(Duration.ofNanos(remaining))
            .header("Content-Type","application/json").header("X-Request-Id",nonce)
            .header("Authorization","Bearer "+token)
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(step))).build();
        try {
            var response = client.send(request,HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode()!=200) throw new Failure(switch (response.statusCode()) {
                case 503 -> "not_configured";
                case 504 -> "timeout";
                case 502 -> json.readTree(response.body()).path("reason").asString("").equals("invalid_output")
                    ? "invalid_output" : "provider";
                default -> "unavailable";
            });
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            mac.update(nonce.getBytes(StandardCharsets.US_ASCII));
            var signature = response.headers().firstValue("X-Response-Mac").orElse("");
            if (!MessageDigest.isEqual(mac.doFinal(response.body()),HexFormat.of().parseHex(signature))) {
                throw new Failure("invalid_output");
            }
            var result = json.readValue(response.body(),Reply.class);
            if (result==null || !MODEL.equals(result.model())) throw new Failure("invalid_output");
            return result;
        } catch (HttpTimeoutException e) {
            throw new Failure("timeout");
        } catch (IOException e) {
            throw new Failure("unavailable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure("cancelled");
        } catch (GeneralSecurityException | IllegalArgumentException | JacksonException e) {
            throw new Failure("invalid_output");
        }
    }
}
