package com.gentics.mesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import com.gentics.mesh.core.db.Database;
import com.gentics.mesh.core.endpoint.admin.LocalConfigApi;
import com.gentics.mesh.core.rest.admin.localconfig.LocalConfigModel;
import com.gentics.mesh.rest.InternalEndpointRoute;
import com.gentics.mesh.rest.impl.InternalEndpointRouteImpl;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.reactivex.Single;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;

/**
 * Test that requests, which wait in the queue of an ordered blocking handler, are handled in their own trace (handover
 * section 4.7: with the agent, queued requests ran in the trace of the first request in the queue).
 */
public class OrderedBlockingHandlerTracingTest {
	private static final int REQUESTS = 20;

	@Rule
	public OpenTelemetryRule otel = OpenTelemetryRule.create();

	private Vertx vertx;

	private HttpServer server;

	@Before
	public void setup() {
		vertx = AgentSimulation.contextPropagatingVertx();
	}

	@After
	public void tearDown() throws Exception {
		if (server != null) {
			server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
		}
		vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
	}

	/**
	 * Send concurrent requests to an endpoint with an ordered blocking handler, each request in its own trace, and check
	 * the trace, in which the handler runs
	 * @throws Exception
	 */
	@Test
	public void testQueuedRequestsKeepTheirTrace() throws Exception {
		Router router = Router.router(vertx);
		new AgentSimulation(otel.getOpenTelemetry()).install(router);

		LocalConfigApi localConfigApi = mock(LocalConfigApi.class);
		when(localConfigApi.getActiveConfig()).thenReturn(Single.just(new LocalConfigModel()));
		InternalEndpointRoute endpoint = new InternalEndpointRouteImpl(router, localConfigApi, mock(Database.class));
		endpoint.path("/update");
		endpoint.method(HttpMethod.POST);

		// trace ID of the request -> trace ID of the current span in the handler
		Map<String, String> handlerTraces = new ConcurrentHashMap<>();
		endpoint.blockingHandler(rc -> {
			handlerTraces.put(traceId(rc.request().getHeader("traceparent")), Span.current().getSpanContext().getTraceId());
			try {
				Thread.sleep(20);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			rc.response().end();
		}, true);

		server = vertx.createHttpServer().requestHandler(router).listen(0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
		HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

		List<String> traceIds = new ArrayList<>();
		List<CompletableFuture<HttpResponse<String>>> responses = new ArrayList<>();
		for (int i = 0; i < REQUESTS; i++) {
			String traceId = String.format("%032x", 0x4d00 + i);
			traceIds.add(traceId);
			responses.add(client.sendAsync(HttpRequest.newBuilder(URI.create("http://localhost:" + server.actualPort() + "/update"))
				.POST(HttpRequest.BodyPublishers.noBody())
				.header("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01")
				.timeout(Duration.ofSeconds(30))
				.build(), HttpResponse.BodyHandlers.ofString()));
		}
		for (CompletableFuture<HttpResponse<String>> response : responses) {
			assertThat(response.get(30, TimeUnit.SECONDS).statusCode()).as("Response status").isEqualTo(200);
		}

		Map<String, String> expected = traceIds.stream().collect(Collectors.toMap(id -> id, id -> id));
		assertThat(handlerTraces).as("Trace of the handler per request trace").isEqualTo(expected);
	}

	/**
	 * Test that the wait for the worker thread is recorded as span in the trace of the request
	 * @throws Exception
	 */
	@Test
	public void testWorkerQueueSpan() throws Exception {
		Router router = Router.router(vertx);
		new AgentSimulation(otel.getOpenTelemetry()).install(router);
		LocalConfigApi localConfigApi = mock(LocalConfigApi.class);
		when(localConfigApi.getActiveConfig()).thenReturn(Single.just(new LocalConfigModel()));
		InternalEndpointRoute endpoint = new InternalEndpointRouteImpl(router, localConfigApi, mock(Database.class));
		endpoint.path("/update");
		endpoint.method(HttpMethod.POST);
		endpoint.blockingHandler(rc -> rc.response().end(), true);
		server = vertx.createHttpServer().requestHandler(router).listen(0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

		String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
		HttpResponse<String> response = HttpClient.newHttpClient().send(
			HttpRequest.newBuilder(URI.create("http://localhost:" + server.actualPort() + "/update"))
				.POST(HttpRequest.BodyPublishers.noBody())
				.header("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01")
				.build(), HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).as("Response status").isEqualTo(200);

		SpanData queue = otel.getSpans().stream().filter(span -> MeshTracing.WORKER_QUEUE_SPAN.equals(span.getName())).findFirst()
			.orElseThrow(() -> new AssertionError("No worker queue span in " + otel.getSpans()));
		assertThat(queue.getTraceId()).as("Trace of the worker queue span").isEqualTo(traceId);
		assertThat(queue.getAttributes().get(MeshTracing.WORKER_ORDERED)).as("Ordered").isTrue();
		assertThat(queue.getEndEpochNanos()).as("End").isGreaterThanOrEqualTo(queue.getStartEpochNanos());
	}

	/**
	 * Get the trace ID from the traceparent header
	 * @param traceparent header value
	 * @return trace ID
	 */
	static String traceId(String traceparent) {
		return traceparent.split("-")[1];
	}
}
