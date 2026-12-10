package com.gentics.mesh.contentrag.service.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import com.gentics.mesh.contentrag.service.es.ElasticsearchGateway;
import com.gentics.mesh.contentrag.service.es.EsException;

import tools.jackson.databind.json.JsonMapper;

class ElasticsearchHealthIndicatorTest {

    private final ElasticsearchGateway es = mock(ElasticsearchGateway.class);
    private final ElasticsearchHealthIndicator indicator = new ElasticsearchHealthIndicator(es);

    @Test
    void greenIstUp() {
        Health health = healthFor("green");

        assertEquals(Status.UP, health.getStatus());
        assertEquals("rag-cluster", health.getDetails().get("cluster_name"));
        assertEquals("green", health.getDetails().get("status"));
    }

    @Test
    void yellowIstUp() {
        assertEquals(Status.UP, healthFor("yellow").getStatus());
    }

    @Test
    void redIstOutOfService() {
        Health health = healthFor("red");

        assertEquals(Status.OUT_OF_SERVICE, health.getStatus());
        assertEquals("red", health.getDetails().get("status"));
    }

    @Test
    void unbekannterStatusIstDown() {
        assertEquals(Status.DOWN, healthFor("purple").getStatus());
    }

    @Test
    void nichtErreichbarerClusterIstDown() {
        when(es.clusterHealth()).thenThrow(new EsException("GET /_cluster/health fehlgeschlagen"));

        Health health = indicator.health();

        assertEquals(Status.DOWN, health.getStatus());
        assertEquals(EsException.class.getName() + ": GET /_cluster/health fehlgeschlagen",
                health.getDetails().get("error"));
    }

    private Health healthFor(String status) {
        when(es.clusterHealth()).thenReturn(JsonMapper.builder().build()
                .readTree("{\"cluster_name\":\"rag-cluster\",\"status\":\"" + status + "\"}"));
        return indicator.health();
    }
}
