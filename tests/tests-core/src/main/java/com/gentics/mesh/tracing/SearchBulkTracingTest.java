package com.gentics.mesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import com.gentics.mesh.core.data.search.Compliance;
import com.gentics.mesh.core.data.search.request.CreateDocumentRequest;
import com.gentics.mesh.core.rest.MeshEvent;
import com.gentics.mesh.distributed.MasterInfoProvider;
import com.gentics.mesh.etc.config.ClusterOptions;
import com.gentics.mesh.etc.config.MeshOptions;
import com.gentics.mesh.etc.config.search.ElasticSearchOptions;
import com.gentics.mesh.search.SearchProvider;
import com.gentics.mesh.search.verticle.ElasticsearchProcessVerticle;
import com.gentics.mesh.search.verticle.IdleChecker;
import com.gentics.mesh.search.verticle.eventhandler.MainEventHandler;
import com.gentics.mesh.search.verticle.eventhandler.SyncEventHandler;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.reactivex.Completable;
import io.reactivex.Flowable;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.json.JsonObject;

/**
 * Test the span of a bulk request to Elasticsearch, which contains requests generated from events (handover section 5.6)
 */
public class SearchBulkTracingTest {
	@Rule
	public OpenTelemetryRule otel = OpenTelemetryRule.create();

	private Vertx vertx;

	private SearchProvider searchProvider;

	/**
	 * Span context, which is current, when the bulk is sent
	 */
	private CompletableFuture<SpanContext> sendContext;

	@Before
	public void setup() throws Exception {
		vertx = Vertx.vertx();

		ElasticSearchOptions searchOptions = new ElasticSearchOptions().setBulkLimit(2).setBulkDebounceTime(100);
		searchOptions.setIndexCheckInterval(0);
		MeshOptions options = mock(MeshOptions.class);
		when(options.getSearchOptions()).thenReturn(searchOptions);
		when(options.getClusterOptions()).thenReturn(new ClusterOptions());

		Compliance compliance = mock(Compliance.class);
		MainEventHandler mainEventHandler = mock(MainEventHandler.class);
		when(mainEventHandler.handledEvents()).thenReturn(List.of(MeshEvent.NODE_UPDATED, MeshEvent.INDEX_SYNC_REQUEST));
		doAnswer(invocation -> Flowable.just(new CreateDocumentRequest("node", "node", UUID.randomUUID().toString(), new JsonObject(), compliance)))
			.when(mainEventHandler).handle(any());

		sendContext = new CompletableFuture<>();
		searchProvider = mock(SearchProvider.class);
		when(searchProvider.refreshIndex()).thenReturn(Completable.complete());
		when(searchProvider.processBulk(anyCollection())).thenAnswer(invocation -> Completable.fromAction(() -> {
			sendContext.complete(Span.current().getSpanContext());
		}));

		ElasticsearchProcessVerticle verticle = new ElasticsearchProcessVerticle(mainEventHandler, searchProvider, new IdleChecker(options),
			mock(SyncEventHandler.class), options, mock(MasterInfoProvider.class));
		vertx.deployVerticle(verticle).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
	}

	@After
	public void tearDown() throws Exception {
		vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
	}

	/**
	 * Publish two events in the traces of two requests and check that the bulk containing their requests is traced with
	 * links to both requests
	 * @throws Exception
	 */
	@Test
	public void testBulkSpanLinksToEvents() throws Exception {
		Span first = publishInSpan("first request");
		Span second = publishInSpan("second request");

		SpanContext bulkContext = sendContext.get(10, TimeUnit.SECONDS);
		SpanData bulk = awaitSpan("Search bulk");
		assertThat(bulk.getParentSpanContext().isValid()).as("Bulk span has a parent").isFalse();
		assertThat(bulk.getAttributes().get(MeshTracing.BACKGROUND)).as("Background marker").isTrue();
		assertThat(bulk.getLinks().stream().map(LinkData::getSpanContext).map(SpanContext::getSpanId).collect(Collectors.toList()))
			.as("Linked spans").containsExactlyInAnyOrder(first.getSpanContext().getSpanId(), second.getSpanContext().getSpanId());
		assertThat(bulk.getTraceId()).as("Trace of the bulk")
			.isNotEqualTo(first.getSpanContext().getTraceId())
			.isNotEqualTo(second.getSpanContext().getTraceId());
		assertThat(bulkContext.getSpanId()).as("Current span while the bulk is sent").isEqualTo(bulk.getSpanId());
	}

	/**
	 * Test that a bulk without requests from traced events is not traced and not sent in a trace context
	 * @throws Exception
	 */
	@Test
	public void testBulkWithoutTraceContext() throws Exception {
		vertx.eventBus().publish(MeshEvent.NODE_UPDATED.address, new JsonObject());
		vertx.eventBus().publish(MeshEvent.NODE_UPDATED.address, new JsonObject());

		SpanContext bulkContext = sendContext.get(10, TimeUnit.SECONDS);
		assertThat(bulkContext.isValid()).as("Trace context while the bulk is sent").isFalse();
		assertThat(otel.getSpans()).as("Exported spans").isEmpty();
	}

	/**
	 * Test that the requests of an index sync are not traced as search bulk, although the sync request carries the trace
	 * context of the caller (the sync has a trace of its own, which links to the caller)
	 * @throws Exception
	 */
	@Test
	public void testSyncRequestsAreNoSearchBulk() throws Exception {
		publishInSpan("sync request", MeshEvent.INDEX_SYNC_REQUEST);
		publishInSpan("another sync request", MeshEvent.INDEX_SYNC_REQUEST);

		SpanContext bulkContext = sendContext.get(10, TimeUnit.SECONDS);
		assertThat(bulkContext.isValid()).as("Trace context while the bulk is sent").isFalse();
		assertThat(otel.getSpans().stream().map(SpanData::getName)).as("Names of the exported spans").doesNotContain("Search bulk");
	}

	private Span publishInSpan(String name) {
		return publishInSpan(name, MeshEvent.NODE_UPDATED);
	}

	private Span publishInSpan(String name, MeshEvent event) {
		Span span = otel.getOpenTelemetry().getTracer("test").spanBuilder(name).startSpan();
		try (Scope scope = span.makeCurrent()) {
			vertx.eventBus().publish(event.address, new JsonObject(), MeshTracing.inject(new DeliveryOptions()));
		} finally {
			span.end();
		}
		return span;
	}

	private SpanData awaitSpan(String name) throws InterruptedException {
		long end = System.currentTimeMillis() + 10_000;
		while (System.currentTimeMillis() < end) {
			List<SpanData> spans = otel.getSpans().stream().filter(span -> name.equals(span.getName())).collect(Collectors.toList());
			if (!spans.isEmpty()) {
				assertThat(spans).as("Spans named " + name).hasSize(1);
				return spans.get(0);
			}
			Thread.sleep(20);
		}
		throw new AssertionError("No span named " + name + " in " + otel.getSpans());
	}
}
