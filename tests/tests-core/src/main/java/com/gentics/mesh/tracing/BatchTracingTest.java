package com.gentics.mesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.Rule;
import org.junit.Test;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.reactivex.Flowable;

/**
 * Test the root spans of background work and the cap on the size of their traces (handover section 5.6)
 */
public class BatchTracingTest {
	@Rule
	public OpenTelemetryRule otel = OpenTelemetryRule.create();

	/**
	 * Test that the root span of background work starts a new trace with the marker, regardless of the current span, and
	 * links only to valid and sampled span contexts
	 */
	@Test
	public void testBackgroundSpan() {
		SpanContext sampled = SpanContext.create("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331", TraceFlags.getSampled(), TraceState.getDefault());
		SpanContext notSampled = SpanContext.create("1af7651916cd43dd8448eb211c80319c", "c7ad6b7169203331", TraceFlags.getDefault(), TraceState.getDefault());

		Span request = otel.getOpenTelemetry().getTracer("test").spanBuilder("request").startSpan();
		try (Scope scope = request.makeCurrent()) {
			MeshTracing.startBackgroundSpan("Background", Attributes.empty(), List.of(sampled, notSampled, SpanContext.getInvalid(), sampled)).end();
		} finally {
			request.end();
		}

		SpanData background = span("Background");
		assertThat(background.getTraceId()).as("Trace of the background span").isNotEqualTo(request.getSpanContext().getTraceId());
		assertThat(background.getParentSpanContext().isValid()).as("Background span has a parent").isFalse();
		assertThat(background.getAttributes().get(MeshTracing.BACKGROUND)).as("Background marker").isTrue();
		assertThat(background.getLinks()).as("Links").hasSize(1);
		assertThat(background.getLinks().get(0).getSpanContext()).as("Link").isEqualTo(sampled);
	}

	/**
	 * Test the cap: detailed batches, batch spans without children, summary spans
	 */
	@Test
	public void testCap() {
		Span root = MeshTracing.startBackgroundSpan("Job", Attributes.empty());
		Context context = MeshTracing.backgroundContext(root);
		try (Scope scope = context.makeCurrent()) {
			BatchTracing batches = new BatchTracing("Batch", "Batches", 10, 3);
			for (int i = 0; i < 250; i++) {
				try (BatchTracing.Batch batch = batches.start(2)) {
					MeshTracing.startSpan("Child").end();
					batch.addCount(BatchTracing.ERRORS, i == 200 ? 1 : 0);
				}
			}
			batches.end();
		}
		BatchTracing.recordTotals(context, root);
		root.end();

		String traceId = root.getSpanContext().getTraceId();
		assertThat(otel.getSpans()).as("Exported spans").allSatisfy(span -> assertThat(span.getTraceId()).isEqualTo(traceId));

		List<SpanData> batchSpans = spans("Batch");
		assertThat(batchSpans).as("Batch spans").hasSize(10)
			.allSatisfy(span -> assertThat(span.getAttributes().get(BatchTracing.ITEMS)).isEqualTo(2L))
			.allSatisfy(span -> assertThat(span.getParentSpanId()).isEqualTo(root.getSpanContext().getSpanId()));

		// only the first 3 batches have child spans
		Set<String> parentsOfChildren = spans("Child").stream().map(SpanData::getParentSpanId).collect(Collectors.toSet());
		assertThat(spans("Child")).as("Child spans").hasSize(3);
		assertThat(parentsOfChildren).as("Parents of the child spans").hasSize(3).isSubsetOf(spanIds(batchSpans));

		// 240 further batches: summaries of 100, 100 and 40 batches
		List<SpanData> summaries = spans("Batches");
		assertThat(summaries.stream().map(span -> span.getAttributes().get(BatchTracing.COUNT)).collect(Collectors.toList()))
			.as("Batches per summary span").containsExactlyInAnyOrder(100L, 100L, 40L);
		assertThat(summaries).as("Summary spans")
			.allSatisfy(span -> assertThat(span.getParentSpanId()).isEqualTo(root.getSpanContext().getSpanId()));
		assertThat(summaries.stream().mapToLong(span -> span.getAttributes().get(BatchTracing.ITEMS)).sum()).as("Items of the summaries")
			.isEqualTo(480L);

		SpanData job = span("Job");
		assertThat(job.getAttributes().get(BatchTracing.COUNT)).as("Batches of the job").isEqualTo(250L);
		assertThat(job.getAttributes().get(BatchTracing.ITEMS)).as("Items of the job").isEqualTo(500L);
		assertThat(job.getAttributes().get(BatchTracing.ERRORS)).as("Errors of the job").isEqualTo(1L);
	}

	/**
	 * Test that the batches are counted per unit of work, also by several instances
	 */
	@Test
	public void testCounterSharedInWork() {
		Span root = MeshTracing.startBackgroundSpan("Sync", Attributes.empty());
		Context context = MeshTracing.backgroundContext(root);
		try (Scope scope = context.makeCurrent()) {
			for (int instance = 0; instance < 2; instance++) {
				BatchTracing batches = new BatchTracing("Bucket", "Buckets", 4, 1);
				for (int i = 0; i < 3; i++) {
					try (BatchTracing.Batch batch = batches.start(1)) {
						MeshTracing.startSpan("Child").end();
					}
				}
				batches.end();
			}
		}
		BatchTracing.recordTotals(context, root);
		root.end();

		assertThat(spans("Bucket")).as("Bucket spans").hasSize(4);
		assertThat(spans("Child")).as("Child spans").hasSize(1);
		assertThat(spans("Buckets")).as("Summary spans").hasSize(1);
		assertThat(spans("Buckets").get(0).getAttributes().get(BatchTracing.COUNT)).as("Buckets of the summary").isEqualTo(2L);
	}

	/**
	 * Test that the work of a lazily emitting flowable runs in the context of its batch, when it is requested from another
	 * context, and that the items are passed on in the context of the subscriber
	 */
	@Test
	public void testFlowableBatch() {
		Span root = MeshTracing.startBackgroundSpan("Sync", Attributes.empty());
		Context context = MeshTracing.backgroundContext(root);
		Flowable<String> buckets;
		try (Scope scope = context.makeCurrent()) {
			BatchTracing batches = new BatchTracing("Bucket", "Buckets", 10, 1);
			buckets = Flowable.range(0, 2)
				.concatMap(bucket -> batches.trace(Flowable.range(0, 3).map(item -> {
					BatchTracing.addToCurrent(BatchTracing.ERRORS, 1);
					MeshTracing.startSpan("Child").end();
					return Span.current().getSpanContext().getSpanId();
				})));
		}

		Span subscriber = otel.getOpenTelemetry().getTracer("test").spanBuilder("subscriber").startSpan();
		List<String> contextsOfItems;
		try (Scope scope = subscriber.makeCurrent()) {
			contextsOfItems = buckets.map(ignore -> Span.current().getSpanContext().getSpanId()).toList().blockingGet();
		} finally {
			subscriber.end();
		}
		BatchTracing.recordTotals(context, root);
		root.end();

		List<SpanData> bucketSpans = spans("Bucket");
		assertThat(bucketSpans).as("Bucket spans").hasSize(2)
			.allSatisfy(span -> assertThat(span.getAttributes().get(BatchTracing.ERRORS)).isEqualTo(3L));
		// the first bucket is detailed
		assertThat(spans("Child")).as("Child spans").hasSize(3)
			.allSatisfy(span -> assertThat(span.getTraceId()).isEqualTo(root.getSpanContext().getTraceId()));
		assertThat(contextsOfItems).as("Current span when the items are passed on").hasSize(6)
			.containsOnly(subscriber.getSpanContext().getSpanId());
	}

	private SpanData span(String name) {
		List<SpanData> spans = spans(name);
		assertThat(spans).as("Spans named " + name).hasSize(1);
		return spans.get(0);
	}

	private List<SpanData> spans(String name) {
		return otel.getSpans().stream().filter(span -> name.equals(span.getName())).collect(Collectors.toList());
	}

	private static Set<String> spanIds(List<SpanData> spans) {
		return spans.stream().map(SpanData::getSpanId).collect(Collectors.toSet());
	}
}
