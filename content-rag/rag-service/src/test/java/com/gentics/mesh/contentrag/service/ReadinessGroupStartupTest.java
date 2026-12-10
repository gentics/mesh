package com.gentics.mesh.contentrag.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Startet den Service mit der Readiness-Gruppe, die das Helm-Chart setzt
 * ({@code content-rag-configmap.yaml}), und ohne erreichbares Elasticsearch.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.endpoint.health.probes.enabled=true",
        "management.endpoint.health.group.readiness.include=readinessState,elasticsearch",
        // Port 1: Verbindung wird sofort abgelehnt.
        "rag.elasticsearch.url=http://127.0.0.1:1",
        "rag.inference.bootstrap=false"
})
class ReadinessGroupStartupTest {

    @LocalServerPort
    private int port;

    @Test
    void readinessIstDownOhneElasticsearch() throws Exception {
        HttpResponse<String> response = get("/actuator/health/readiness");

        assertEquals(503, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"DOWN\""), response.body());
    }

    @Test
    void livenessBleibtUpOhneElasticsearch() throws Exception {
        HttpResponse<String> response = get("/actuator/health/liveness");

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"UP\""), response.body());
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }
}
