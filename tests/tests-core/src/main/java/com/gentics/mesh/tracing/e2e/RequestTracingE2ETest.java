package com.gentics.mesh.tracing.e2e;

import static com.gentics.mesh.test.TestDataProvider.PROJECT_NAME;
import static com.gentics.mesh.test.TestSize.FULL;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import org.apache.commons.io.IOUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.gentics.mesh.core.db.Tx;
import com.gentics.mesh.etc.config.MeshOptions;
import com.gentics.mesh.log.RouterLoggerHandlerImpl;
import com.gentics.mesh.router.RouterStorage;
import com.gentics.mesh.test.MeshOptionChanger;
import com.gentics.mesh.test.MeshTestSetting;
import com.gentics.mesh.test.context.AbstractMeshTest;
import com.gentics.mesh.tracing.MeshTracing;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.Layout;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;
import ch.qos.logback.core.read.ListAppender;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.vertx.core.json.JsonObject;

/**
 * Test the tracing of requests with the real OpenTelemetry Java agent, configured like the Mesh image (sampler
 * <code>gentics_mesh</code> of the Mesh extension). Runs only in the surefire execution "tracing-tests" of the HSQLDB
 * connector. Requests are sent with {@link RawHttp}, so that they carry no trace context of the test JVM.
 */
@MeshTestSetting(testSize = FULL, startServer = true, customOptionChanger = RequestTracingE2ETest.Options.class)
public class RequestTracingE2ETest extends AbstractMeshTest {
	public final static AttributeKey<String> HTTP_ROUTE = AttributeKey.stringKey("http.route");

	public final static AttributeKey<List<String>> REQUEST_ID = AttributeKey.stringArrayKey("http.request.header.x-request-id");

	public final static String ORIGIN = "https://browser.example.com";

	/**
	 * Options like in production: ordered blocking handlers (the test context switches them off), CORS enabled
	 */
	public static class Options implements MeshOptionChanger {
		@Override
		public void change(MeshOptions options) {
			options.getVertxOptions().setOrderedBlockingHandlers(true);
			options.getHttpServerOptions().setEnableCors(true);
			options.getHttpServerOptions().setCorsAllowedOriginPattern(ORIGIN);
		}
	}

	private String token;

	@Before
	public void setup() throws Exception {
		token = RawHttp.login(port(), user().getUsername(), data().getUserInfo().getPassword());
		// the login and the requests of the test context's client are traced as well
		ExportedSpans.resetWhenQuiet(500);
	}

	@After
	public void tearDown() {
		ExportedSpans.reset();
	}

	/**
	 * Test that requests are traced with one server span as root, which is named after the route template (with
	 * <code>/api/:apiversion</code> and <code>:project</code>), that the trace ID is returned in the header and that the
	 * user ID and the request ID are recorded (M-R1, M-R6, M-R7)
	 * @throws Exception
	 */
	@Test
	public void testRouteNames() throws Exception {
		RawHttp.Response response = RawHttp.get(port(), "/api/v2/users", auth("X-Request-Id", "e2e-users"));
		assertThat(response.status()).as("Status").isEqualTo(200);
		SpanData root = assertRequestTrace(response, "GET", "/api/:apiversion/users");
		assertThat(root.getAttributes().get(MeshTracing.USER_ID)).as("User ID").isEqualTo(userUuid());
		assertThat(root.getAttributes().get(REQUEST_ID)).as("Request ID").containsExactly("e2e-users");

		response = RawHttp.get(port(), "/api/v2/" + PROJECT_NAME + "/nodes/" + contentUuid(), auth());
		assertThat(response.status()).as("Status").isEqualTo(200);
		List<SpanData> trace = ExportedSpans.trace(response.header(MeshTracing.TRACE_ID_HEADER));
		assertRequestTrace(response, "GET", "/api/:apiversion/:project/nodes/:nodeUuid");
		assertThat(trace).as("Spans of the node request").extracting(SpanData::getName)
			.contains("Authenticate", "Load project", "Worker queue", "Transaction", "Transform to REST", "Send response")
			.noneMatch(name -> name.contains(PROJECT_NAME));
		assertThat(trace).as("Routes of the node request").allSatisfy(span -> assertThat(String.valueOf(span.getAttributes().get(HTTP_ROUTE)))
			.doesNotContain(PROJECT_NAME));
	}

	/**
	 * Test that not found and failed requests are traced and return the trace ID (M-R6)
	 * @throws Exception
	 */
	@Test
	public void testNotFoundAndFailure() throws Exception {
		RawHttp.Response response = RawHttp.get(port(), "/api/v2/" + PROJECT_NAME + "/nodes/" + UUID.randomUUID().toString().replace("-", ""), auth());
		assertThat(response.status()).as("Status of the unknown node").isEqualTo(404);
		assertRequestTrace(response, "GET", "/api/:apiversion/:project/nodes/:nodeUuid");

		response = RawHttp.get(port(), "/api/v2/doesnotexist", auth());
		assertThat(response.status()).as("Status of the unknown path").isEqualTo(404);
		SpanData root = ExportedSpans.assertServerRooted(ExportedSpans.trace(response.header(MeshTracing.TRACE_ID_HEADER)));
		assertThat(root.getAttributes().get(AttributeKey.longKey("http.response.status_code"))).as("Status of the span").isEqualTo(404L);

		// there is no endpoint, which fails on purpose, so add one to the running server
		for (RouterStorage storage : meshDagger().routerStorageRegistry().getInstances()) {
			storage.root().apiRouter().getRouter().route("/tracing-e2e/failure").handler(rc -> {
				throw new IllegalStateException("Tracing e2e failure");
			});
		}
		response = RawHttp.get(port(), "/api/v2/tracing-e2e/failure", auth());
		assertThat(response.status()).as("Status of the failing request").isEqualTo(500);
		root = ExportedSpans.assertServerRooted(ExportedSpans.trace(response.header(MeshTracing.TRACE_ID_HEADER)));
		assertThat(root.getStatus().getStatusCode()).as("Status of the failed span").isEqualTo(StatusCode.ERROR);
		assertThat(root.getEvents()).as("Events of the failed span").anySatisfy(event -> {
			assertThat(event.getName()).isEqualTo("exception");
			assertThat(event.getAttributes().get(AttributeKey.stringKey("exception.message"))).isEqualTo("Tracing e2e failure");
		});
	}

	/**
	 * Test that the user ID is not set for the anonymous user (M-R7)
	 * @throws Exception
	 */
	@Test
	public void testAnonymousWithoutUserId() throws Exception {
		RawHttp.Response response = RawHttp.get(port(), "/api/v2/auth/me");
		assertThat(response.status()).as("Status").isEqualTo(200);
		assertThat(new JsonObject(response.body()).getString("username")).as("User").isEqualTo("anonymous");

		List<SpanData> trace = ExportedSpans.trace(response.header(MeshTracing.TRACE_ID_HEADER));
		SpanData root = ExportedSpans.assertServerRooted(trace);
		assertThat(root.getAttributes().get(MeshTracing.USER_ID)).as("User ID of an anonymous request").isNull();
		assertThat(ExportedSpans.named(trace, "Authenticate")).as("Authentication spans")
			.anySatisfy(span -> assertThat(span.getAttributes().get(MeshTracing.AUTH_METHOD)).isEqualTo("anonymous"));
	}

	/**
	 * Test that a request with a sampled <code>traceparent</code> joins the caller's trace, and that browsers may send
	 * the trace context and read the trace ID (M-R3)
	 * @throws Exception
	 */
	@Test
	public void testCallerTraceAndCors() throws Exception {
		String callerTraceId = "4bf92f3577b34da6a3ce929d0e0e4736";
		String callerSpanId = "00f067aa0ba902b7";

		RawHttp.Response preflight = RawHttp.request(port(), "OPTIONS", "/api/v2/users", null, "Origin", ORIGIN,
			"Access-Control-Request-Method", "GET", "Access-Control-Request-Headers", "authorization,traceparent,tracestate");
		assertThat(preflight.status()).as("Status of the preflight request").isBetween(200, 204);
		assertThat(preflight.header("Access-Control-Allow-Origin")).as("Allowed origin").isEqualTo(ORIGIN);
		assertThat(preflight.header("Access-Control-Allow-Headers").toLowerCase()).as("Allowed headers").contains("traceparent", "tracestate");

		RawHttp.Response response = RawHttp.get(port(), "/api/v2/users",
			auth("Origin", ORIGIN, "traceparent", "00-" + callerTraceId + "-" + callerSpanId + "-01", "tracestate", "caller=1"));
		assertThat(response.status()).as("Status").isEqualTo(200);
		assertThat(response.header(MeshTracing.TRACE_ID_HEADER)).as("Trace ID header").isEqualTo(callerTraceId);
		assertThat(response.header("Access-Control-Expose-Headers")).as("Exposed headers").containsIgnoringCase(MeshTracing.TRACE_ID_HEADER);

		// (the OTLP conversion of the test receiver does not keep the "remote" flag of the parent)
		SpanData root = ExportedSpans.assertServerRooted(ExportedSpans.trace(callerTraceId));
		assertThat(root.getParentSpanId()).as("Parent span (the caller's span)").isEqualTo(callerSpanId);
	}

	/**
	 * Test that a request with a <code>traceparent</code>, which is not sampled, is traced under the caller's trace ID
	 * (requests of callers, which do not record their own work, e.g. background work of the CMS)
	 * @throws Exception
	 */
	@Test
	public void testNotSampledCaller() throws Exception {
		String callerTraceId = "5c0a7c2e3f1b4d6e8a9b0c1d2e3f4a5b";
		String callerSpanId = "1a2b3c4d5e6f7081";

		RawHttp.Response response = RawHttp.get(port(), "/api/v2/users",
			auth("traceparent", "00-" + callerTraceId + "-" + callerSpanId + "-00", "tracestate", "caller=1"));
		assertThat(response.status()).as("Status").isEqualTo(200);
		assertThat(response.header(MeshTracing.TRACE_ID_HEADER)).as("Trace ID header").isEqualTo(callerTraceId);

		SpanData root = ExportedSpans.assertServerRooted(ExportedSpans.trace(callerTraceId));
		assertThat(root.getParentSpanId()).as("Parent span (the caller's span)").isEqualTo(callerSpanId);
	}

	/**
	 * Test that a request with a <code>traceparent</code>, which is not sampled, is not traced, when the caller marked its own
	 * request as excluded from tracing in the trace state (<code>gentics=excluded</code>, e.g. a request of the Blackbox
	 * exporter to Portal | Java)
	 * @throws Exception
	 */
	@Test
	public void testNotSampledCallerExcluded() throws Exception {
		String callerTraceId = "6d1b8d3f4a2c5e7f9b0c1d2e3f4a5b6c";
		String callerSpanId = "2b3c4d5e6f708192";

		RawHttp.Response response = RawHttp.get(port(), "/api/v2/users",
			auth("traceparent", "00-" + callerTraceId + "-" + callerSpanId + "-00", "tracestate", "other=1,gentics=excluded"));
		assertThat(response.status()).as("Status").isEqualTo(200);
		assertThat(response.header(MeshTracing.TRACE_ID_HEADER)).as("Trace ID header").isNull();
		ExportedSpans.assertNothingExported(1_500, "a request of a caller, which excluded its request from tracing");
	}

	/**
	 * Test that the health endpoints, the monitoring server and the event bus are not traced (M-R5)
	 * @throws Exception
	 */
	@Test
	public void testExclusions() throws Exception {
		List<RawHttp.Response> responses = new ArrayList<>();
		for (String path : List.of("/api/v2/health/live", "/api/v2/health/ready", "/api/v1/health/live", "/api/v2/eventbus/info")) {
			responses.add(RawHttp.get(port(), path));
		}
		int monitoringPort = options().getMonitoringOptions().getPort();
		for (String path : List.of("/api/v2/health/live", "/api/v2/health/ready", "/api/v2/metrics", "/api/v2/status", "/api/v2/versions")) {
			responses.add(RawHttp.get(monitoringPort, path));
		}
		RawHttp.Response websocket = RawHttp.get(port(), "/api/v2/eventbus/websocket", "Connection", "Upgrade", "Upgrade", "websocket",
			"Sec-WebSocket-Version", "13", "Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==");
		assertThat(websocket.status()).as("Status of the websocket upgrade").isEqualTo(101);
		responses.add(websocket);

		assertThat(responses).as("Responses").allSatisfy(response -> {
			// health/ready answers 503 in the test context, so only check that the endpoints exist
			assertThat(response.status()).as("Status").isNotEqualTo(404);
			assertThat(response.header(MeshTracing.TRACE_ID_HEADER)).as("Trace ID header").isNull();
		});
		ExportedSpans.assertNothingExported(1_500, "health, monitoring and event bus requests");
	}

	/**
	 * Test that Mesh exports nothing while it is idle (M-R4)
	 * @throws Exception
	 */
	@Test
	public void testIdle() throws Exception {
		ExportedSpans.assertNothingExported(5_000, "5 seconds without requests");
	}

	/**
	 * Test that concurrent writes (with ordered blocking handlers, as in production) each keep their work in their own
	 * trace (M-R2, handover section 4.4 "Ordered blockingHandler under concurrency")
	 * @throws Exception
	 */
	@Test
	public void testConcurrentWrites() throws Exception {
		assertThat(options().getVertxOptions().isOrderedBlockingHandlers()).as("Ordered blocking handlers").isTrue();
		int count = 20;
		ExecutorService executor = Executors.newFixedThreadPool(count);
		List<Future<RawHttp.Response>> futures = new ArrayList<>();
		try {
			for (int i = 0; i < count; i++) {
				String body = new JsonObject().put("firstname", "Traced " + i).encode();
				futures.add(executor.submit(() -> RawHttp.json(port(), "POST", "/api/v2/users/" + userUuid(), body, auth())));
			}
			List<String> traceIds = new ArrayList<>();
			for (Future<RawHttp.Response> future : futures) {
				RawHttp.Response response = future.get();
				assertThat(response.status()).as("Status").isEqualTo(200);
				traceIds.add(response.header(MeshTracing.TRACE_ID_HEADER));
			}
			assertThat(Set.copyOf(traceIds)).as("Trace IDs").hasSize(count);

			for (String traceId : traceIds) {
				List<SpanData> trace = ExportedSpans.trace(traceId);
				SpanData root = ExportedSpans.assertServerRooted(trace);
				assertThat(root.getName()).as("Name of the request span").isEqualTo("POST /api/:apiversion/users/:userUuid");
				assertThat(trace).as("Spans of trace " + traceId).extracting(SpanData::getName)
					.contains("Worker queue", "Transaction", "Dispatch events", "Send response");
				assertThat(ExportedSpans.named(trace, "Dispatch events")).as("Event dispatch of trace " + traceId).hasSize(1);
				assertThat(ExportedSpans.named(trace, "Worker queue")).as("Worker queue spans of trace " + traceId)
					.anySatisfy(span -> assertThat(span.getAttributes().get(MeshTracing.WORKER_ORDERED)).isTrue());
			}
		} finally {
			executor.shutdownNow();
		}
	}

	/**
	 * Test that an upload with a file has the spans for hashing and processing the upload in its trace (handover section 4.4 h)
	 * @throws Exception
	 */
	@Test
	public void testUpload() throws Exception {
		String nodeUuid = contentUuid();
		try (Tx tx = tx()) {
			prepareSchema(tx.nodeDao().findByUuidGlobal(nodeUuid), "image/.*", "image");
			tx.success();
		}
		ExportedSpans.resetWhenQuiet(500);

		String boundary = "tracing-e2e-boundary";
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"version\"\r\n\r\ndraft\r\n").getBytes(StandardCharsets.UTF_8));
		body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"language\"\r\n\r\nen\r\n").getBytes(StandardCharsets.UTF_8));
		body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"blume.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n")
			.getBytes(StandardCharsets.UTF_8));
		body.write(IOUtils.toByteArray(getClass().getResourceAsStream("/pictures/blume.jpg")));
		body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

		RawHttp.Response response = RawHttp.request(port(), "POST", "/api/v2/" + PROJECT_NAME + "/nodes/" + nodeUuid + "/binary/image",
			body.toByteArray(), auth("Content-Type", "multipart/form-data; boundary=" + boundary));
		assertThat(response.status()).as("Status of the upload: " + response.body()).isIn(200, 201);

		List<SpanData> trace = ExportedSpans.trace(response.header(MeshTracing.TRACE_ID_HEADER));
		SpanData root = assertRequestTrace(response, "POST", "/api/:apiversion/:project/nodes/:nodeUuid/binary/:fieldName");
		assertThat(ExportedSpans.descendants(trace, root)).as("Descendants of the upload request").extracting(SpanData::getName)
			.contains("Load project", "Hash upload", "Process upload", "Transaction");
	}

	/**
	 * Test that log lines written while a request is handled carry the trace ID (in the MDC, in the line written with
	 * the default log pattern and in the exported log records), and that requests, which the sampler drops, get a
	 * trace ID in the log as well (M-R8)
	 * @throws Exception
	 */
	@Test
	public void testTraceIdInLogs() throws Exception {
		Logger logger = (Logger) LoggerFactory.getLogger(RouterLoggerHandlerImpl.class);
		Level level = logger.getLevel();
		boolean additive = logger.isAdditive();
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		logger.setLevel(Level.INFO);
		logger.setAdditive(false);
		LoggerContext defaultContext = new LoggerContext();
		try {
			RawHttp.Response response = RawHttp.get(port(), "/api/v2/users", auth());
			String traceId = response.header(MeshTracing.TRACE_ID_HEADER);
			ExportedSpans.trace(traceId);
			RawHttp.get(port(), "/api/v2/health/ready");

			ILoggingEvent usersLine = accessLogEvent(appender, "/api/v2/users");
			assertThat(usersLine.getMDCPropertyMap()).as("MDC of the access log line").containsEntry("trace_id", traceId);
			assertThat(defaultLayout(defaultContext).doLayout(usersLine)).as("Access log line with the default pattern")
				.contains("[c.g.m.l.RouterLoggerHandlerImpl] trace_id=" + traceId + " - ");
			assertThat(ExportedSpans.logRecords(traceId)).as("Exported log records of the request")
				.anySatisfy(record -> assertThat(record.getBodyValue().asString()).contains("/api/v2/users"));

			// the sampler drops the health request, but the agent puts a trace ID into the MDC nevertheless
			ILoggingEvent healthLine = accessLogEvent(appender, "/api/v2/health/ready");
			String healthTraceId = healthLine.getMDCPropertyMap().get("trace_id");
			assertThat(healthTraceId).as("Trace ID in the access log line of the health request").matches("[0-9a-f]{32}");
			Thread.sleep(1_000);
			assertThat(ExportedSpans.trace(ExportedSpans.all(), healthTraceId)).as("Exported spans of the health request").isEmpty();
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(level);
			logger.setAdditive(additive);
			defaultContext.stop();
		}
	}

	/**
	 * Assert that the trace of the response has one server span as root, which is named after the method and the route
	 * @param response response
	 * @param method request method
	 * @param route expected route template
	 * @return root span
	 * @throws InterruptedException
	 */
	private SpanData assertRequestTrace(RawHttp.Response response, String method, String route) throws InterruptedException {
		String traceId = response.header(MeshTracing.TRACE_ID_HEADER);
		assertThat(traceId).as("Trace ID header").matches("[0-9a-f]{32}");
		List<SpanData> trace = ExportedSpans.trace(traceId);
		SpanData root = ExportedSpans.assertServerRooted(trace);
		assertThat(trace.stream().filter(span -> span.getKind() == SpanKind.SERVER)).as("Server spans").hasSize(1);
		assertThat(root.getName()).as("Name of the request span").isEqualTo(method + " " + route);
		assertThat(root.getAttributes().get(HTTP_ROUTE)).as("Route of the request span").isEqualTo(route);
		return root;
	}

	/**
	 * Get the request headers with the authorization header added
	 * @param headers other headers as name/value pairs
	 * @return headers
	 */
	private String[] auth(String... headers) {
		return RawHttp.auth(token, headers);
	}

	/**
	 * Get the access log event of the request to the given path
	 * @param appender appender of the access log
	 * @param path request path
	 * @return log event
	 */
	private ILoggingEvent accessLogEvent(ListAppender<ILoggingEvent> appender, String path) {
		List<ILoggingEvent> events = appender.list.stream().filter(event -> event.getFormattedMessage().contains(" " + path + " "))
			.collect(Collectors.toList());
		assertThat(events).as("Access log lines of " + path + " in " + appender.list.stream().map(ILoggingEvent::getFormattedMessage)
			.collect(Collectors.toList())).hasSize(1);
		return events.get(0);
	}

	/**
	 * Get the layout of the console appender of the default logging configuration (<code>logback.default.xml</code>)
	 * @param context logger context to configure
	 * @return layout
	 * @throws Exception
	 */
	@SuppressWarnings("unchecked")
	private Layout<ILoggingEvent> defaultLayout(LoggerContext context) throws Exception {
		JoranConfigurator configurator = new JoranConfigurator();
		configurator.setContext(context);
		configurator.doConfigure(getClass().getResource("/logback.default.xml"));
		ConsoleAppender<ILoggingEvent> console = (ConsoleAppender<ILoggingEvent>) context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("STDOUT");
		return ((LayoutWrappingEncoder<ILoggingEvent>) console.getEncoder()).getLayout();
	}
}
