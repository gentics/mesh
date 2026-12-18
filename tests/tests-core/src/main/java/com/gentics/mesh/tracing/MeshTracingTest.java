package com.gentics.mesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import com.gentics.mesh.core.rest.MeshEvent;
import com.gentics.mesh.core.rest.event.impl.MeshElementEventModelImpl;
import com.gentics.mesh.etc.config.MeshOptions;
import com.gentics.mesh.event.MeshEventSender;
import com.gentics.mesh.event.impl.EventQueueBatchImpl;
import com.gentics.mesh.util.SearchWaitUtilImpl;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.reactivex.Completable;
import io.reactivex.Single;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.json.JsonObject;

/**
 * Test cases for {@link MeshTracing} and the spans of Mesh, which do not need a running Mesh instance
 */
public class MeshTracingTest {
	@Rule
	public OpenTelemetryRule otel = OpenTelemetryRule.create();

	private Vertx vertx;

	@Before
	public void setup() {
		vertx = Vertx.vertx();
	}

	@After
	public void tearDown() throws Exception {
		vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
	}

	@Test
	public void testInject() {
		Span span = otel.getOpenTelemetry().getTracer("test").spanBuilder("request").startSpan();
		DeliveryOptions options;
		try (Scope scope = span.makeCurrent()) {
			options = MeshTracing.inject(new DeliveryOptions());
		} finally {
			span.end();
		}

		assertThat(options.getHeaders().get("traceparent")).as("traceparent header")
			.isEqualTo("00-" + span.getSpanContext().getTraceId() + "-" + span.getSpanContext().getSpanId() + "-"
				+ span.getSpanContext().getTraceFlags().asHex());
	}

	@Test
	public void testInjectWithoutSpan() {
		assertThat(MeshTracing.inject(new DeliveryOptions()).getHeaders()).as("Headers").isNull();
	}

	/**
	 * Test that the dispatched events carry the trace context and the dispatch is recorded as span
	 * @throws Exception
	 */
	@Test
	public void testDispatchEvents() throws Exception {
		CompletableFuture<MultiMap> headers = new CompletableFuture<>();
		vertx.eventBus().<JsonObject>consumer(MeshEvent.USER_CREATED.address, message -> headers.complete(message.headers()))
			.completion().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
		MeshOptions options = mock(MeshOptions.class);
		when(options.getNodeName()).thenReturn("node1");
		EventQueueBatchImpl batch = new EventQueueBatchImpl(vertx, options);
		MeshElementEventModelImpl event = new MeshElementEventModelImpl();
		event.setEvent(MeshEvent.USER_CREATED);
		event.setUuid("4b1d4b0f6c3a4a0e9d4b0f6c3a4a0e9d");
		batch.add(event);

		Span request = otel.getOpenTelemetry().getTracer("test").spanBuilder("request").startSpan();
		try (Scope scope = request.makeCurrent()) {
			batch.dispatch();
		} finally {
			request.end();
		}

		SpanData dispatch = span("Dispatch events");
		assertThat(dispatch.getParentSpanId()).as("Parent of the dispatch span").isEqualTo(request.getSpanContext().getSpanId());
		assertThat(dispatch.getAttributes().get(AttributeKey.longKey("mesh.events.count"))).as("Event count").isEqualTo(1L);
		MultiMap received = headers.get(10, TimeUnit.SECONDS);
		assertThat(received.get("traceparent")).as("traceparent header of the event")
			.isEqualTo("00-" + dispatch.getTraceId() + "-" + dispatch.getSpanId() + "-" + dispatch.getSpanContext().getTraceFlags().asHex());
		assertThat(received.get(EventQueueBatchImpl.SENDER_HEADER)).as("Sender header").isEqualTo("node1");
	}

	@Test
	public void testNoDispatchSpanWithoutEvents() {
		new EventQueueBatchImpl(vertx, mock(MeshOptions.class)).dispatch();

		assertThat(otel.getSpans()).as("Spans").isEmpty();
	}

	/**
	 * Test the span covering the wait for the search to be idle, with search work pending
	 * @throws Exception
	 */
	@Test
	public void testWaitForSearchIdle() throws Exception {
		io.vertx.reactivex.core.Vertx rxVertx = new io.vertx.reactivex.core.Vertx(vertx);
		vertx.eventBus().consumer(MeshEvent.IS_SEARCH_IDLE.address, message -> message.reply(false));
		vertx.eventBus().consumer(MeshEvent.SEARCH_FLUSH_REQUEST.address,
			message -> vertx.setTimer(100, id -> vertx.eventBus().publish(MeshEvent.SEARCH_IDLE.address, null)));
		vertx.eventBus().consumer(MeshEvent.SEARCH_REFRESH_REQUEST.address, message -> message.reply(null));
		SearchWaitUtilImpl util = new SearchWaitUtilImpl(new MeshEventSender(rxVertx), mock(MeshOptions.class));

		Span request = otel.getOpenTelemetry().getTracer("test").spanBuilder("request").startSpan();
		Completable wait;
		try (Scope scope = request.makeCurrent()) {
			wait = util.waitForIdle();
			// subscribed in the context of the request, like the search handlers do
			assertThat(wait.blockingAwait(10, TimeUnit.SECONDS)).as("Wait completed").isTrue();
		} finally {
			request.end();
		}

		SpanData span = span("Wait for search idle");
		assertThat(span.getParentSpanId()).as("Parent").isEqualTo(request.getSpanContext().getSpanId());
		assertThat(span.getEndEpochNanos() - span.getStartEpochNanos()).as("Duration in ns").isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(100));
	}

	@Test
	public void testTraceSingleRecordsError() {
		Single<String> failing = MeshTracing.traceSingle("Failing", Single.error(new IllegalStateException("failed")));

		assertThatThrownBy(failing::blockingGet).hasMessage("failed");

		SpanData span = span("Failing");
		assertThat(span.getStatus().getStatusCode()).as("Status").isEqualTo(StatusCode.ERROR);
		assertThat(span.getEvents()).as("Events").hasSize(1);
	}

	@Test
	public void testTraceSingleIsLazy() {
		Single<String> single = MeshTracing.traceSingle("Lazy", Single.fromCallable(() -> Span.current().getSpanContext().getSpanId()));
		assertThat(otel.getSpans()).as("Spans before subscription").isEmpty();

		String spanIdInSource = single.blockingGet();

		assertThat(spanIdInSource).as("Current span in the source").isEqualTo(span("Lazy").getSpanId());
	}

	@Test
	public void testInSpanRecordsError() {
		assertThatThrownBy(() -> MeshTracing.inSpan("Failing", () -> {
			throw new IllegalStateException("failed");
		})).hasMessage("failed");

		assertThat(span("Failing").getStatus().getStatusCode()).as("Status").isEqualTo(StatusCode.ERROR);
	}

	/**
	 * Get the exported span with the given name
	 * @param name name
	 * @return span
	 */
	private SpanData span(String name) {
		return otel.getSpans().stream().filter(span -> name.equals(span.getName())).findFirst()
			.orElseThrow(() -> new AssertionError("No span " + name + " in " + otel.getSpans()));
	}
}
