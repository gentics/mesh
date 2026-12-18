package com.gentics.mesh.tracing;

import java.util.LinkedHashMap;
import java.util.Map;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import io.reactivex.Flowable;

/**
 * Spans for the batches of long-running background work (migration batches, buckets of the index sync), with a cap on
 * the size of the trace:
 * <ul>
 * <li>the first {@code detailedBatches} batches of the work get a span with all child spans (transactions, JDBC, ...),</li>
 * <li>the following batches up to {@code maxBatchSpans} get a span, but their work runs in a context whose current span
 * is not sampled, so the (parent-based) sampler drops all child spans,</li>
 * <li>all further batches are summarized in one span per {@link #SUMMARY_SIZE} batches (child of the root span of the
 * work), also without child spans.</li>
 * </ul>
 * The batches are counted per unit of background work: the counter is part of the context created by
 * {@link MeshTracing#backgroundContext(Span)}, and {@link #recordTotals(Context, Span)} must be called when the root span
 * of the work ends. Without such a context, each instance counts on its own and {@link #end()} ends its open summary span.
 */
public class BatchTracing {
	/**
	 * Number of batches summarized in one summary span
	 */
	public static final int SUMMARY_SIZE = 100;

	/**
	 * Span attribute: the number of items of the batch (or of all batches of a summary or of the work), if known
	 */
	public static final AttributeKey<Long> ITEMS = AttributeKey.longKey("mesh.batch.items");

	/**
	 * Span attribute: the number of errors of the batch (or of all batches of a summary or of the work)
	 */
	public static final AttributeKey<Long> ERRORS = AttributeKey.longKey("mesh.batch.errors");

	/**
	 * Span attribute of summary spans and of the root span of the work: the number of batches
	 */
	public static final AttributeKey<Long> COUNT = AttributeKey.longKey("mesh.batch.count");

	private static final ContextKey<Counter> COUNTER = ContextKey.named("mesh.tracing.batch.counter");

	private static final ContextKey<Batch> BATCH = ContextKey.named("mesh.tracing.batch");

	private final String batchName;

	private final String summaryName;

	private final int maxBatchSpans;

	private final int detailedBatches;

	private final Context parent;

	private final Counter counter;

	private final boolean localCounter;

	/**
	 * Create an instance for the batches of the work in the current context
	 *
	 * @param batchName Name of the batch spans
	 * @param summaryName Name of the summary spans
	 * @param maxBatchSpans Maximum number of batch spans per unit of work, before batches are summarized
	 * @param detailedBatches Number of batches per unit of work, which get child spans
	 */
	public BatchTracing(String batchName, String summaryName, int maxBatchSpans, int detailedBatches) {
		this.batchName = batchName;
		this.summaryName = summaryName;
		this.maxBatchSpans = maxBatchSpans;
		this.detailedBatches = detailedBatches;
		this.parent = Context.current();
		Counter fromContext = parent.get(COUNTER);
		this.localCounter = fromContext == null;
		this.counter = localCounter ? new Counter(parent) : fromContext;
	}

	/**
	 * Add a new batch counter to the given context (the context of the root span of the work)
	 *
	 * @param context The context
	 * @return The context with the counter
	 */
	static Context withCounter(Context context) {
		return context.with(COUNTER, new Counter(context));
	}

	/**
	 * End the open summary span of the work in the given context, and record the totals of its batches (if there were
	 * batches) on the span. Call this when the root span of the work ends.
	 *
	 * @param context The context of the work
	 * @param span The root span of the work
	 */
	public static void recordTotals(Context context, Span span) {
		Counter counter = context.get(COUNTER);
		if (counter == null) {
			return;
		}
		synchronized (counter) {
			counter.endSummary();
			if (counter.batches > 0) {
				span.setAttribute(COUNT, (long) counter.batches);
				// the number of items is not known for batches traced as flowable
				if (counter.items > 0) {
					span.setAttribute(ITEMS, counter.items);
				}
				span.setAttribute(ERRORS, counter.errors);
			}
		}
	}

	/**
	 * Add the given value to a count of the batch, whose context is current (no-op outside of a batch)
	 *
	 * @param key The attribute key of the count
	 * @param value The value to add
	 */
	public static void addToCurrent(AttributeKey<Long> key, long value) {
		Batch batch = Context.current().get(BATCH);
		if (batch != null) {
			batch.addCount(key, value);
		}
	}

	/**
	 * Start the next batch and make its context current. The batch must be closed in the same thread.
	 *
	 * @param items The number of items of the batch
	 * @return The batch
	 */
	public Batch start(long items) {
		Batch batch = open(items);
		batch.scope = batch.context.makeCurrent();
		return batch;
	}

	/**
	 * Trace the given flowable as the next batch, from the subscription to the termination or cancellation. The flowable is
	 * subscribed and requested in the context of the batch.
	 *
	 * @param <T> Type of the items
	 * @param source The source
	 * @return The traced flowable
	 */
	public <T> Flowable<T> trace(Flowable<T> source) {
		return Flowable.defer(() -> {
			Batch batch = open(0);
			return MeshTracing.withContext(source, batch.context)
				.doOnError(batch::recordError)
				.doFinally(batch::end);
		});
	}

	/**
	 * Call this when the work of this instance is done. Without a counter of the work in the context, this ends the open
	 * summary span (otherwise, {@link #recordTotals(Context, Span)} does).
	 */
	public void end() {
		if (localCounter) {
			synchronized (counter) {
				counter.endSummary();
			}
		}
	}

	private Batch open(long items) {
		synchronized (counter) {
			int index = counter.batches++;
			counter.items += items;
			Batch batch;
			if (index < maxBatchSpans) {
				Span span = MeshTracing.tracer().spanBuilder(batchName).setParent(parent).startSpan();
				batch = new Batch(span, null);
				batch.context = (index < detailedBatches ? parent.with(span) : parent.with(notSampled(span))).with(BATCH, batch);
			} else {
				Summary summary = counter.summary(summaryName);
				batch = new Batch(summary.span, summary);
				batch.context = parent.with(notSampled(summary.span)).with(BATCH, batch);
			}
			if (items > 0) {
				batch.addCount(ITEMS, items);
			}
			return batch;
		}
	}

	/**
	 * Create a span, which has the IDs of the given span, but is not sampled. Spans started with it as parent are dropped by
	 * a parent-based sampler and are not recorded.
	 *
	 * @param span The span
	 * @return The not sampled span
	 */
	private static Span notSampled(Span span) {
		SpanContext spanContext = span.getSpanContext();
		return Span.wrap(SpanContext.create(spanContext.getTraceId(), spanContext.getSpanId(), TraceFlags.getDefault(),
			spanContext.getTraceState()));
	}

	/**
	 * Counter of the batches of a unit of work, with its open summary span. Access is synchronized on the instance.
	 */
	private static class Counter {
		private final Context root;

		private int batches;

		private long items;

		private long errors;

		private Summary summary;

		private Counter(Context root) {
			this.root = root;
		}

		/**
		 * Get the open summary span or start a new one, and count a batch for it
		 */
		private Summary summary(String name) {
			// a full summary is ended by its last batch
			if (summary == null || summary.batches >= SUMMARY_SIZE) {
				summary = new Summary(MeshTracing.tracer().spanBuilder(name).setParent(root).startSpan());
			}
			summary.batches++;
			return summary;
		}

		private void endSummary() {
			if (summary != null) {
				summary.end();
				summary = null;
			}
		}
	}

	/**
	 * A summary span with its counts
	 */
	private static class Summary {
		private final Span span;

		private final Map<AttributeKey<Long>, Long> counts = new LinkedHashMap<>();

		private int batches;

		private int endedBatches;

		private Summary(Span span) {
			this.span = span;
		}

		private void end() {
			span.setAttribute(COUNT, (long) batches);
			counts.forEach(span::setAttribute);
			span.end();
		}
	}

	/**
	 * A batch (with its own span or as part of a summary span)
	 */
	public class Batch implements AutoCloseable {
		private final Span span;

		private final Summary summary;

		private final Map<AttributeKey<Long>, Long> counts = new LinkedHashMap<>();

		private Context context;

		private Scope scope;

		private Batch(Span span, Summary summary) {
			this.span = span;
			this.summary = summary;
		}

		/**
		 * Add the given value to a count of the batch (recorded as span attribute, summed up for summary spans)
		 *
		 * @param key The attribute key of the count
		 * @param value The value to add
		 */
		public void addCount(AttributeKey<Long> key, long value) {
			synchronized (counter) {
				if (key.equals(ERRORS)) {
					counter.errors += value;
				}
				(summary != null ? summary.counts : counts).merge(key, value, Long::sum);
			}
		}

		private void recordError(Throwable error) {
			addCount(ERRORS, 1);
			if (summary == null) {
				MeshTracing.recordError(span, error);
			}
		}

		private void end() {
			synchronized (counter) {
				if (summary == null) {
					counts.forEach(span::setAttribute);
					span.end();
				} else if (++summary.endedBatches >= SUMMARY_SIZE) {
					// the summary is full and all its batches are done
					summary.end();
					if (counter.summary == summary) {
						counter.summary = null;
					}
				}
			}
		}

		/**
		 * End the batch and restore the previous context
		 */
		@Override
		public void close() {
			if (scope != null) {
				scope.close();
			}
			end();
		}
	}
}
