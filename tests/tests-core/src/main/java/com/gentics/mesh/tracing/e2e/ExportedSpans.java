package com.gentics.mesh.tracing.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.instrumentation.testing.internal.TelemetryConverter;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.testing.internal.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.testing.internal.proto.collector.trace.v1.ExportTraceServiceRequest;

/**
 * Spans and log records exported by the OpenTelemetry Java agent, which runs Mesh in the tracing tests.
 *
 * <p>
 *     The agent exports them with OTLP (http/protobuf) to the receiver started by this class on the port given by the
 *     system property {@code tracing.otlp.port} (see the execution "tracing-tests" in the pom of the HSQLDB connector).
 *     The instrumentation of the JDK HTTP server is switched off for the tests, so the receiver is not traced itself.
 * </p>
 */
public final class ExportedSpans {
	/**
	 * Maximum time in milliseconds to wait for the spans of a request
	 */
	public final static long TIMEOUT_MS = 10_000;

	private final static List<SpanData> SPANS = new CopyOnWriteArrayList<>();

	private final static List<LogRecordData> LOG_RECORDS = new CopyOnWriteArrayList<>();

	static {
		Integer port = Integer.getInteger("tracing.otlp.port");
		if (port == null) {
			throw new IllegalStateException("The tracing tests need the OpenTelemetry Java agent, run them with the surefire execution \"tracing-tests\"");
		}
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("localhost", port), 0);
			server.createContext("/v1/traces", exchange -> receive(exchange,
					body -> SPANS.addAll(TelemetryConverter.getSpanData(ExportTraceServiceRequest.parseFrom(body).getResourceSpansList()))));
			server.createContext("/v1/logs", exchange -> receive(exchange,
					body -> LOG_RECORDS.addAll(TelemetryConverter.getLogRecordData(ExportLogsServiceRequest.parseFrom(body).getResourceLogsList()))));
			server.start();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private ExportedSpans() {
	}

	/**
	 * Wait until nothing was exported for the given time (e.g. the requests of the test setup), then remove all
	 * received spans and log records
	 * @param quietMillis time without exports in milliseconds
	 * @throws InterruptedException
	 */
	public static void resetWhenQuiet(long quietMillis) throws InterruptedException {
		long end = System.currentTimeMillis() + 6 * TIMEOUT_MS;
		int count = -1;
		while (System.currentTimeMillis() < end) {
			int current = SPANS.size() + LOG_RECORDS.size();
			if (current == count) {
				break;
			}
			count = current;
			Thread.sleep(quietMillis);
		}
		reset();
	}

	/**
	 * Remove all received spans and log records
	 */
	public static void reset() {
		SPANS.clear();
		LOG_RECORDS.clear();
	}

	/**
	 * Get all received spans
	 * @return spans
	 */
	public static List<SpanData> all() {
		return new ArrayList<>(SPANS);
	}

	/**
	 * Get all received log records
	 * @return log records
	 */
	public static List<LogRecordData> logRecords() {
		return new ArrayList<>(LOG_RECORDS);
	}

	/**
	 * Wait until log records with the given trace ID were exported and return them
	 * @param traceId trace ID
	 * @return log records of the trace
	 * @throws InterruptedException
	 */
	public static List<LogRecordData> logRecords(String traceId) throws InterruptedException {
		long end = System.currentTimeMillis() + TIMEOUT_MS;
		while (System.currentTimeMillis() < end) {
			List<LogRecordData> records = logRecords().stream().filter(r -> r.getSpanContext().getTraceId().equals(traceId))
					.collect(Collectors.toList());
			if (!records.isEmpty()) {
				return records;
			}
			Thread.sleep(100);
		}
		return fail("No log records of trace " + traceId + " were exported within " + TIMEOUT_MS + " ms, exported log records: " + logRecords());
	}

	/**
	 * Wait until the root span of the trace with the given ID was exported and return all spans of the trace
	 * @param traceId trace ID
	 * @return spans of the trace
	 * @throws InterruptedException
	 */
	public static List<SpanData> trace(String traceId) throws InterruptedException {
		assertThat(traceId).as("Trace ID").isNotBlank();
		long end = System.currentTimeMillis() + TIMEOUT_MS;
		while (System.currentTimeMillis() < end) {
			List<SpanData> trace = trace(all(), traceId);
			// the root is the span without a parent or the server span (whose parent may be the caller's span), which ends last
			if (trace.stream().anyMatch(s -> !s.getParentSpanContext().isValid() || s.getKind() == SpanKind.SERVER)) {
				// the spans of the request may still be in the export batch of the root span
				Thread.sleep(200);
				return trace(all(), traceId);
			}
			Thread.sleep(100);
		}
		return fail("Root span of trace " + traceId + " was not exported within " + TIMEOUT_MS + " ms, exported spans: " + all());
	}

	/**
	 * Get the spans of the trace with the given ID
	 * @param spans spans
	 * @param traceId trace ID
	 * @return spans of the trace
	 */
	public static List<SpanData> trace(List<SpanData> spans, String traceId) {
		return spans.stream().filter(s -> s.getTraceId().equals(traceId)).collect(Collectors.toList());
	}

	/**
	 * Wait until at least the given number of spans with the given name were exported and return them
	 * @param name span name
	 * @param count number of spans
	 * @param timeoutMillis maximum time to wait in milliseconds
	 * @return spans with the name
	 * @throws InterruptedException
	 */
	public static List<SpanData> awaitSpans(String name, int count, long timeoutMillis) throws InterruptedException {
		long end = System.currentTimeMillis() + timeoutMillis;
		List<SpanData> spans = named(all(), name);
		while (spans.size() < count && System.currentTimeMillis() < end) {
			Thread.sleep(100);
			spans = named(all(), name);
		}
		assertThat(spans).as("Spans named " + name).hasSizeGreaterThanOrEqualTo(count);
		return spans;
	}

	/**
	 * Wait until a span matching the predicate was exported and return it
	 * @param description description of the span
	 * @param predicate predicate
	 * @param timeoutMillis maximum time to wait in milliseconds
	 * @return span
	 * @throws InterruptedException
	 */
	public static SpanData await(String description, Predicate<SpanData> predicate, long timeoutMillis) throws InterruptedException {
		long end = System.currentTimeMillis() + timeoutMillis;
		while (System.currentTimeMillis() < end) {
			Optional<SpanData> span = all().stream().filter(predicate).findFirst();
			if (span.isPresent()) {
				return span.get();
			}
			Thread.sleep(100);
		}
		return fail(description + " was not exported within " + timeoutMillis + " ms, exported spans: "
				+ all().stream().map(SpanData::getName).collect(Collectors.toList()));
	}

	/**
	 * Get the root span of the trace and assert that it is a server span and all other spans of the trace are its descendants
	 * @param trace spans of the trace
	 * @return root span
	 */
	public static SpanData assertServerRooted(List<SpanData> trace) {
		SpanData root = assertRooted(trace);
		assertThat(root.getKind()).as("Kind of the root span " + root.getName()).isEqualTo(SpanKind.SERVER);
		return root;
	}

	/**
	 * Get the root span of the trace and assert that it is the only span of the trace, whose parent is not part of the
	 * trace (it has no parent or the parent is the caller's span), so all other spans of the trace are its descendants
	 * @param trace spans of the trace
	 * @return root span
	 */
	public static SpanData assertRooted(List<SpanData> trace) {
		Map<String, SpanData> bySpanId = trace.stream().collect(Collectors.toMap(SpanData::getSpanId, Function.identity()));
		List<SpanData> roots = trace.stream().filter(s -> !bySpanId.containsKey(s.getParentSpanId())).collect(Collectors.toList());
		assertThat(roots).as("Spans of the trace without a parent in the trace").hasSize(1);
		return roots.get(0);
	}

	/**
	 * Get the direct and indirect children of the given span
	 * @param trace spans of the trace
	 * @param parent parent span
	 * @return descendants
	 */
	public static List<SpanData> descendants(List<SpanData> trace, SpanData parent) {
		Set<String> ids = new HashSet<>(Set.of(parent.getSpanId()));
		boolean added = true;
		while (added) {
			added = trace.stream().filter(s -> ids.contains(s.getParentSpanId())).map(SpanData::getSpanId).anyMatch(ids::add);
		}
		return trace.stream().filter(s -> s != parent && ids.contains(s.getSpanId())).collect(Collectors.toList());
	}

	/**
	 * Get the direct children of the given span
	 * @param trace spans of the trace
	 * @param parent parent span
	 * @return children
	 */
	public static List<SpanData> children(List<SpanData> trace, SpanData parent) {
		return trace.stream().filter(s -> s.getParentSpanId().equals(parent.getSpanId())).collect(Collectors.toList());
	}

	/**
	 * Get the spans with the given name
	 * @param spans spans
	 * @param name span name
	 * @return spans with the name
	 */
	public static List<SpanData> named(List<SpanData> spans, String name) {
		return spans.stream().filter(s -> s.getName().equals(name)).collect(Collectors.toList());
	}

	/**
	 * Assert that no span is exported during the given time
	 * @param millis time to wait in milliseconds
	 * @param description description of what was done
	 * @throws InterruptedException
	 */
	public static void assertNothingExported(long millis, String description) throws InterruptedException {
		Thread.sleep(millis);
		assertThat(all()).as("Spans exported for " + description).isEmpty();
	}

	/**
	 * Read the body of the OTLP request, pass it to the consumer and answer with an empty response
	 * @param exchange exchange
	 * @param consumer consumer of the body
	 * @throws IOException
	 */
	private static void receive(HttpExchange exchange, BodyConsumer consumer) throws IOException {
		try (InputStream in = exchange.getRequestBody()) {
			consumer.accept(in.readAllBytes());
			exchange.getResponseHeaders().add("Content-Type", "application/x-protobuf");
			exchange.sendResponseHeaders(200, -1);
		} catch (Exception e) {
			e.printStackTrace();
			exchange.sendResponseHeaders(500, -1);
		} finally {
			exchange.close();
		}
	}

	/**
	 * Consumer of an OTLP request body
	 */
	@FunctionalInterface
	private interface BodyConsumer {
		void accept(byte[] body) throws Exception;
	}
}
