package io.tillweave.reports;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class AgentClientTest {
    @Test
    void acceptsOnlySignedReplyBoundToThisRequest() throws Exception {
        var json = new JsonMapper();
        var key = UUID.randomUUID().toString();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        var nonces = new ArrayList<String>();
        var body = json.writeValueAsBytes(Map.of("model",AgentClient.MODEL,"call","call_step",
            "tool","breakdown","position",0,"inputTokens",100,"outputTokens",15,"cachedTokens",0));
        server.createContext("/step", exchange -> {
            try (exchange) {
                if (!("Bearer "+key).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(403,-1);
                    return;
                }
                var step = json.readTree(exchange.getRequestBody());
                if (!step.path("required").get(0).path("tool").asString().equals("breakdown")) {
                    exchange.sendResponseHeaders(400,-1);
                    return;
                }
                nonces.add(exchange.getRequestHeaders().getFirst("X-Request-Id"));
                // Replay the first valid signature on the second request.
                mac.update(nonces.getFirst().getBytes(StandardCharsets.US_ASCII));
                exchange.getResponseHeaders().add("X-Response-Mac",HexFormat.of().formatHex(mac.doFinal(body)));
                exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var client = new AgentClient(json,"http://127.0.0.1:"+server.getAddress().getPort(),key,"");
            long budget = TimeUnit.SECONDS.toNanos(3);
            var step = new AgentClient.Step("解释这次变化",1,List.of(new InquiryAnswers.Use(InquiryEvidence.Tool.breakdown,0)),
                Map.of("compare.0.net","-700.00"),List.of());
            assertEquals(InquiryEvidence.Tool.breakdown,client.step(step,budget).tool());
            assertEquals("invalid_output",assertThrows(AgentClient.Failure.class,()->client.step(step,budget)).reason);
        } finally {
            server.stop(0);
        }
    }
}
