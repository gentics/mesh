package com.gentics.mesh.contentrag.service.status;

import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.stereotype.Component;

import com.gentics.mesh.contentrag.service.es.ElasticsearchGateway;

import tools.jackson.databind.JsonNode;

/**
 * Health-Contributor {@code elasticsearch} (Name aus dem Bean-Namen ohne Suffix
 * {@code HealthIndicator}). Das Helm-Chart nimmt ihn in die Readiness-Gruppe auf
 * ({@code readinessState,elasticsearch}), damit ein Pod ohne erreichbaren Cluster aus dem
 * Service genommen wird; die Liveness bleibt davon unberuehrt.
 *
 * <p>Eigene Implementierung, weil der Elasticsearch-Indikator von Spring Boot 4 einen
 * {@code Rest5Client} voraussetzt, der Service aber den Low-Level-{@code RestClient} nutzt
 * (siehe {@code ElasticsearchConfig}).
 *
 * <p>green und yellow gelten als UP, red als OUT_OF_SERVICE. Ist der Cluster nicht erreichbar,
 * meldet {@link AbstractHealthIndicator} DOWN.
 */
@Component("elasticsearchHealthIndicator")
public class ElasticsearchHealthIndicator extends AbstractHealthIndicator {

    private final ElasticsearchGateway es;

    /**
     * @param es ES-Gateway
     */
    public ElasticsearchHealthIndicator(ElasticsearchGateway es) {
        super("Elasticsearch-Health-Check fehlgeschlagen");
        this.es = es;
    }

    @Override
    protected void doHealthCheck(Health.Builder builder) {
        JsonNode health = es.clusterHealth();
        String status = health.path("status").asString("");
        switch (status) {
            case "green", "yellow" -> builder.up();
            case "red" -> builder.outOfService();
            default -> builder.down();
        }
        builder.withDetail("cluster_name", health.path("cluster_name").asString(""))
                .withDetail("status", status);
    }
}
