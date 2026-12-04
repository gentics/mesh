package com.gentics.mesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;

/**
 * Test that the handlers after the body handler run in the context of the request, also for multipart uploads with a
 * file part (handover section 4.7: with the agent, the context was lost for these uploads).
 */
public class UploadContextTracingTest {
	private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

	private static final String BOUNDARY = "meshtracingboundary";

	@Rule
	public OpenTelemetryRule otel = OpenTelemetryRule.create();

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private Vertx vertx;

	private MeshRouterFixture fixture;

	/**
	 * Trace of the current span in the endpoint handler, per request trace
	 */
	private final Map<String, String> handlerTraces = new ConcurrentHashMap<>();

	@Before
	public void setup() throws Exception {
		vertx = AgentSimulation.contextPropagatingVertx();
		Path uploads = folder.newFolder("uploads").toPath();
		fixture = new MeshRouterFixture(vertx, uploads);
		new AgentSimulation(otel.getOpenTelemetry()).install(fixture.rootRouter().getRouter());
		fixture.rootRouter().apiRouter().createSubRouter("upload").route().method(HttpMethod.POST).handler(rc -> {
			handlerTraces.put(OrderedBlockingHandlerTracingTest.traceId(rc.request().getHeader("traceparent")),
				Span.current().getSpanContext().getTraceId());
			rc.response().end("uploads: " + rc.fileUploads().size());
		});
		fixture.start();
	}

	@After
	public void tearDown() throws Exception {
		if (fixture != null) {
			fixture.close();
		}
		vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
	}

	/**
	 * Test a multipart request with a file part
	 * @throws Exception
	 */
	@Test
	public void testMultipartWithFile() throws Exception {
		String body = "--" + BOUNDARY + "\r\n"
			+ "Content-Disposition: form-data; name=\"language\"\r\n\r\n"
			+ "en\r\n"
			+ "--" + BOUNDARY + "\r\n"
			+ "Content-Disposition: form-data; name=\"binary\"; filename=\"test.txt\"\r\n"
			+ "Content-Type: text/plain\r\n\r\n"
			+ "x".repeat(64 * 1024) + "\r\n"
			+ "--" + BOUNDARY + "--\r\n";

		assertThat(fixture.send(HttpRequest.newBuilder()
			.header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
			.header("traceparent", "00-" + TRACE_ID + "-00f067aa0ba902b7-01")
			.POST(HttpRequest.BodyPublishers.ofString(body)), "/api/v2/upload").body())
			.as("Response").isEqualTo("uploads: 1");

		assertThat(handlerTraces).as("Trace of the handler per request trace").containsExactly(Map.entry(TRACE_ID, TRACE_ID));
	}
}
