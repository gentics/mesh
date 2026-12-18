package com.gentics.mesh.tracing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;
import org.reactivestreams.Subscription;

import com.gentics.mesh.shared.SharedKeys;
import com.google.common.collect.MapMaker;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.instrumentation.api.instrumenter.LocalRootSpan;
import io.opentelemetry.instrumentation.api.semconv.http.HttpServerRoute;
import io.opentelemetry.instrumentation.api.semconv.http.HttpServerRouteSource;
import io.reactivex.Completable;
import io.reactivex.Flowable;
import io.reactivex.FlowableSubscriber;
import io.reactivex.Single;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.impl.BlockingHandlerDecorator;

/**
 * Helpers for the tracing of requests with the OpenTelemetry Java agent.
 *
 * <p>
 *     The agent creates the server span of every request. These helpers add what the agent does not know (the route
 *     template, the user, the trace ID response header, spans for work without I/O) and keep the context of the request
 *     where the agent loses it. Without the agent, all helpers do nothing.
 * </p>
 * <p>
 *     Background work (jobs, index sync, search bulks, binary check) gets traces of its own, started with
 *     {@link #startBackgroundSpan(String, Attributes, Collection)}.
 * </p>
 */
public final class MeshTracing {
	/**
	 * Name of the response header containing the trace ID
	 */
	public static final String TRACE_ID_HEADER = "X-Trace-Id";

	/**
	 * Span attribute for the ID of the authenticated user (OpenTelemetry semantic conventions)
	 */
	public static final AttributeKey<String> USER_ID = AttributeKey.stringKey("user.id");

	/**
	 * Span attribute of the worker queue span: whether the blocking handler is ordered
	 */
	public static final AttributeKey<Boolean> WORKER_ORDERED = AttributeKey.booleanKey("mesh.worker.ordered");

	/**
	 * Span attribute of the authentication span: the authentication method
	 */
	public static final AttributeKey<String> AUTH_METHOD = AttributeKey.stringKey("mesh.auth.method");

	/**
	 * Name of the tracer for spans created by Mesh
	 */
	public static final String INSTRUMENTATION_NAME = "com.gentics.mesh";

	/**
	 * Key of the routing context data containing the OpenTelemetry context of the request
	 */
	public static final String REQUEST_CONTEXT_KEY = "mesh.tracing.context";

	/**
	 * Start of the route templates of the API. The agent names all API requests with this route (from the route of the
	 * version handler), and the longer route wins, so all route templates set by Mesh start with it.
	 */
	public static final String API_ROUTE = "/api/:" + SharedKeys.API_VERSION_CONTEXT_KEY;

	/**
	 * Name of the span covering the wait for a worker thread
	 */
	public static final String WORKER_QUEUE_SPAN = "Worker queue";

	/**
	 * Span attribute marking the root span of background work. The sampler of the Mesh extension samples root spans with
	 * this attribute, so it must be set before the span is started.
	 */
	public static final AttributeKey<Boolean> BACKGROUND = AttributeKey.booleanKey("mesh.background");

	/**
	 * Span attribute of the root span of a job: the job UUID
	 */
	public static final AttributeKey<String> JOB_UUID = AttributeKey.stringKey("mesh.job.uuid");

	/**
	 * Span attribute of the span, which enqueued jobs (the server span of the request): the UUIDs of the jobs
	 */
	public static final AttributeKey<List<String>> JOB_UUIDS = AttributeKey.stringArrayKey("mesh.job.uuid");

	/**
	 * Span attribute of the root span of a job: the job type
	 */
	public static final AttributeKey<String> JOB_TYPE = AttributeKey.stringKey("mesh.job.type");

	/**
	 * Maximum number of links of a background span (the default link limit of the SDK)
	 */
	public static final int MAX_LINKS = 128;

	/**
	 * Job UUIDs, which were added to spans by {@link #addJobUuid(String)} (the API cannot read attributes of a span).
	 * Weak keys, compared by identity.
	 */
	private static final Map<Span, List<String>> ENQUEUED_JOBS = new MapMaker().weakKeys().makeMap();

	private static final TextMapGetter<MultiMap> HEADERS = new TextMapGetter<>() {
		@Override
		public Iterable<String> keys(MultiMap carrier) {
			return carrier.names();
		}

		@Override
		public String get(MultiMap carrier, String key) {
			return carrier != null ? carrier.get(key) : null;
		}
	};

	private MeshTracing() {
	}

	/**
	 * Get the tracer for spans created by Mesh.
	 *
	 * @return The tracer
	 */
	public static Tracer tracer() {
		return GlobalOpenTelemetry.getTracer(INSTRUMENTATION_NAME);
	}

	/**
	 * Start a span with the given name as child of the current span. The caller must end it.
	 *
	 * @param name The span name
	 * @return The span
	 */
	public static Span startSpan(String name) {
		return tracer().spanBuilder(name).startSpan();
	}

	/**
	 * Run the action in a span with the given name (child of the current span). An exception thrown by the action is
	 * recorded on the span.
	 *
	 * @param <T> Type of the result
	 * @param name The span name
	 * @param action The action
	 * @return The result of the action
	 */
	public static <T> T inSpan(String name, Supplier<T> action) {
		return inSpan(name, Attributes.empty(), action);
	}

	/**
	 * Run the action in a span with the given name and attributes (child of the current span). An exception thrown by the
	 * action is recorded on the span.
	 *
	 * @param <T> Type of the result
	 * @param name The span name
	 * @param attributes The span attributes
	 * @param action The action
	 * @return The result of the action
	 */
	public static <T> T inSpan(String name, Attributes attributes, Supplier<T> action) {
		Span span = tracer().spanBuilder(name).setAllAttributes(attributes).startSpan();
		try (Scope scope = span.makeCurrent()) {
			return action.get();
		} catch (RuntimeException | Error e) {
			recordError(span, e);
			throw e;
		} finally {
			span.end();
		}
	}

	/**
	 * Record the given error on the span and set its status to error.
	 *
	 * @param span The span
	 * @param error The error
	 */
	public static void recordError(Span span, Throwable error) {
		span.recordException(error);
		span.setStatus(StatusCode.ERROR);
	}

	/**
	 * Handler for the start of every request: store the context of the request in the routing context (see
	 * {@link #restoreRequestContext(RoutingContext)}, {@link #requestSpan(RoutingContext)}) and add the trace ID as response
	 * header {@link #TRACE_ID_HEADER}, if the request is sampled. The header is added when the headers are written, so it
	 * is also present on failure and not-found responses. Then continue with the next handler.
	 *
	 * @param rc The routing context
	 */
	public static void requestHandler(RoutingContext rc) {
		Context context = Context.current();
		rc.put(REQUEST_CONTEXT_KEY, context);

		SpanContext spanContext = Span.fromContext(context).getSpanContext();
		if (spanContext.isValid() && spanContext.isSampled()) {
			String traceId = spanContext.getTraceId();
			rc.addHeadersEndHandler(v -> rc.response().putHeader(TRACE_ID_HEADER, traceId));
		}

		rc.next();
	}

	/**
	 * Handler, which continues with the next handler in the context of the request, if the current context does not
	 * belong to the trace of the request (e.g. because it was lost while the body of a multipart upload was written).
	 *
	 * @param rc The routing context
	 */
	public static void restoreRequestContext(RoutingContext rc) {
		Context context = requestContext(rc);
		if (context == Context.current()) {
			rc.next();
			return;
		}
		try (Scope scope = context.makeCurrent()) {
			rc.next();
		}
	}

	/**
	 * Get the context of the request: the current context, if it belongs to the trace of the request (it may contain
	 * more than the context stored by {@link #requestHandler(RoutingContext)}), otherwise the stored context.
	 *
	 * @param rc The routing context
	 * @return The context
	 */
	public static Context requestContext(RoutingContext rc) {
		Context current = Context.current();
		Context stored = rc.get(REQUEST_CONTEXT_KEY);
		if (stored == null || sameTrace(Span.fromContext(stored), Span.fromContext(current))) {
			return current;
		}
		return stored;
	}

	/**
	 * Get the span of the request (the server span), as stored by {@link #requestHandler(RoutingContext)}, or the current
	 * span, if nothing was stored.
	 *
	 * @param rc The routing context
	 * @return The span, never null
	 */
	public static Span requestSpan(RoutingContext rc) {
		Context context = rc.get(REQUEST_CONTEXT_KEY);
		return context != null ? Span.fromContext(context) : Span.current();
	}

	/**
	 * Create a handler, which runs the given handler on a worker thread like {@link io.vertx.ext.web.Route#blockingHandler(Handler, boolean)},
	 * but in the context which is current when the request reaches it (the agent propagates the context of the first task
	 * of an ordered queue to all tasks queued behind it). Records the time between the submission and the start on the
	 * worker as span {@link #WORKER_QUEUE_SPAN}.
	 *
	 * @param handler The blocking handler
	 * @param ordered Whether the handler is executed in order with the other ordered blocking tasks of the context
	 * @return The handler
	 */
	public static Handler<RoutingContext> blockingHandler(Handler<RoutingContext> handler, boolean ordered) {
		return rc -> {
			Context context = requestContext(rc);
			Instant submitted = Instant.now();
			new BlockingHandlerDecorator(worker -> {
				try (Scope scope = context.makeCurrent()) {
					tracer().spanBuilder(WORKER_QUEUE_SPAN)
						.setStartTimestamp(submitted)
						.setAttribute(WORKER_ORDERED, ordered)
						.startSpan()
						.end();
					handler.handle(worker);
				}
			}, ordered).handle(rc);
		};
	}

	/**
	 * Set the route template as {@code http.route} (and in the name) of the server span of the request. As with the
	 * routes set by the agent, the longest route of a request wins.
	 *
	 * @param rc The routing context
	 * @param route The route template, e.g. {@code /api/:apiversion/:project/nodes/:nodeUuid}
	 */
	public static void updateRoute(RoutingContext rc, String route) {
		HttpServerRoute.update(requestContext(rc), HttpServerRouteSource.NESTED_CONTROLLER, route);
	}

	/**
	 * Add the ID of the user to the span of the request, if the span is recorded.
	 *
	 * @param rc The routing context
	 * @param userId The user ID, may be null
	 */
	public static void setUserId(RoutingContext rc, String userId) {
		Span span = requestSpan(rc);
		if (span.isRecording() && StringUtils.isNotBlank(userId)) {
			span.setAttribute(USER_ID, userId);
		}
	}

	/**
	 * Record the exception on the span of the request, if the span is recorded.
	 *
	 * @param rc The routing context
	 * @param exception The exception, may be null
	 */
	public static void recordException(RoutingContext rc, Throwable exception) {
		Span span = requestSpan(rc);
		if (exception != null && span.isRecording()) {
			span.recordException(exception);
		}
	}

	/**
	 * Add the trace context of the current context ({@code traceparent}, {@code tracestate}) as headers to the delivery
	 * options of an event-bus message.
	 *
	 * @param options The delivery options
	 * @return The delivery options
	 */
	public static DeliveryOptions inject(DeliveryOptions options) {
		GlobalOpenTelemetry.getPropagators().getTextMapPropagator().inject(Context.current(), options,
			(carrier, key, value) -> carrier.addHeader(key, value));
		return options;
	}

	/**
	 * Trace the given single as span with the given name, from the subscription to the success or error. The source is
	 * subscribed in the context of the span, so work started by the subscription becomes a child of the span.
	 *
	 * @param <T> Type of the result
	 * @param name The span name
	 * @param source The source
	 * @return The traced single
	 */
	public static <T> Single<T> traceSingle(String name, Single<T> source) {
		return Single.defer(() -> {
			Span span = startSpan(name);
			Context context = Context.current().with(span);
			return Single.<T>wrap(observer -> {
				try (Scope scope = context.makeCurrent()) {
					source.subscribe(observer);
				}
			}).doOnError(error -> recordError(span, error)).doFinally(span::end);
		});
	}

	/**
	 * Trace the given completable as span with the given name, see {@link #traceSingle(String, Single)}.
	 *
	 * @param name The span name
	 * @param source The source
	 * @return The traced completable
	 */
	public static Completable traceCompletable(String name, Completable source) {
		return Completable.defer(() -> {
			Span span = startSpan(name);
			Context context = Context.current().with(span);
			return Completable.wrap(observer -> {
				try (Scope scope = context.makeCurrent()) {
					source.subscribe(observer);
				}
			}).doOnError(error -> recordError(span, error)).doFinally(span::end);
		});
	}

	/**
	 * Start the root span of background work: a new trace (no parent, also not the current span), kind INTERNAL, with the
	 * attribute {@link #BACKGROUND} set before the start, so that the sampler sees it. The caller must end the span.
	 *
	 * @param name The span name
	 * @param attributes Further attributes
	 * @param links Span contexts to link to (e.g. of the requests, which caused the work). Only valid and sampled ones are
	 *        linked, at most {@link #MAX_LINKS}.
	 * @return The span
	 */
	public static Span startBackgroundSpan(String name, Attributes attributes, Collection<SpanContext> links) {
		SpanBuilder builder = tracer().spanBuilder(name)
			.setNoParent()
			.setSpanKind(SpanKind.INTERNAL)
			.setAttribute(BACKGROUND, true)
			.setAllAttributes(attributes);
		links.stream()
			.filter(link -> link.isValid() && link.isSampled())
			.distinct()
			.limit(MAX_LINKS)
			.forEach(builder::addLink);
		return builder.startSpan();
	}

	/**
	 * Start the root span of background work without links, see {@link #startBackgroundSpan(String, Attributes, Collection)}.
	 *
	 * @param name The span name
	 * @param attributes Further attributes
	 * @return The span
	 */
	public static Span startBackgroundSpan(String name, Attributes attributes) {
		return startBackgroundSpan(name, attributes, Collections.emptyList());
	}

	/**
	 * Create the context for the work under the root span of background work: the span, without anything of the current
	 * context, plus a counter for the batches of the work ({@link BatchTracing}).
	 *
	 * @param span The root span
	 * @return The context
	 */
	public static Context backgroundContext(Span span) {
		return BatchTracing.withCounter(Context.root().with(span));
	}

	/**
	 * Trace the given completable as background work in its own trace (see {@link #startBackgroundSpan(String, Attributes)}),
	 * from the subscription to the termination or disposal. The source is subscribed in the {@link #backgroundContext(Span)}.
	 * When the span ends, the totals of the batches are recorded on it ({@link BatchTracing#recordTotals(Context, Span)}).
	 *
	 * @param name The span name
	 * @param attributes Further attributes
	 * @param source The source
	 * @return The traced completable
	 */
	public static Completable traceBackground(String name, Attributes attributes, Completable source) {
		return Completable.defer(() -> {
			Span span = startBackgroundSpan(name, attributes);
			Context context = backgroundContext(span);
			return Completable.wrap(observer -> {
				try (Scope scope = context.makeCurrent()) {
					source.subscribe(observer);
				}
			}).doOnError(error -> recordError(span, error)).doFinally(() -> {
				BatchTracing.recordTotals(context, span);
				span.end();
			});
		});
	}

	/**
	 * Trace the given flowable as span with the given name (child of the current span), from the subscription to the
	 * termination or cancellation. The flowable is subscribed and requested in the context of the span (see
	 * {@link #withContext(Flowable, Context)}).
	 *
	 * @param <T> Type of the items
	 * @param name The span name
	 * @param source The source
	 * @return The traced flowable
	 */
	public static <T> Flowable<T> traceFlowable(String name, Flowable<T> source) {
		return Flowable.defer(() -> {
			Span span = startSpan(name);
			return withContext(source, Context.current().with(span))
				.doOnError(error -> recordError(span, error))
				.doFinally(span::end);
		});
	}

	/**
	 * Run the subscription to the flowable and every request for items in the given context. Sources, which emit their
	 * items lazily (e.g. while generating search requests from the database), emit them while they are requested, so
	 * their work runs in the given context, regardless of the thread and context of the subscriber. The items and the
	 * termination are passed on in the context of the latest request.
	 *
	 * @param <T> Type of the items
	 * @param source The source
	 * @param context The context
	 * @return The flowable
	 */
	public static <T> Flowable<T> withContext(Flowable<T> source, Context context) {
		return Flowable.fromPublisher(subscriber -> {
			AtomicReference<Context> downstream = new AtomicReference<>(Context.current());
			try (Scope scope = context.makeCurrent()) {
				source.subscribe(new FlowableSubscriber<T>() {
					@Override
					public void onSubscribe(Subscription subscription) {
						try (Scope downstreamScope = downstream.get().makeCurrent()) {
							subscriber.onSubscribe(new Subscription() {
								@Override
								public void request(long n) {
									downstream.set(Context.current());
									try (Scope requestScope = context.makeCurrent()) {
										subscription.request(n);
									}
								}

								@Override
								public void cancel() {
									subscription.cancel();
								}
							});
						}
					}

					@Override
					public void onNext(T item) {
						try (Scope downstreamScope = downstream.get().makeCurrent()) {
							subscriber.onNext(item);
						}
					}

					@Override
					public void onError(Throwable error) {
						try (Scope downstreamScope = downstream.get().makeCurrent()) {
							subscriber.onError(error);
						}
					}

					@Override
					public void onComplete() {
						try (Scope downstreamScope = downstream.get().makeCurrent()) {
							subscriber.onComplete();
						}
					}
				});
			}
		});
	}

	/**
	 * Get the local root span of the given context (with the agent: the server span of the request), or the span of the
	 * context, if it has no local root span (e.g. background work).
	 *
	 * @param context The context
	 * @return The span, never null
	 */
	public static Span localRootSpan(Context context) {
		Span span = LocalRootSpan.fromContextOrNull(context);
		return span != null ? span : Span.fromContext(context);
	}

	/**
	 * Add the UUID of an enqueued job to the attribute {@link #JOB_UUIDS} of the local root span (the server span of the
	 * request), or of the current span, if there is no local root span (e.g. in a job, which enqueues another job). The
	 * root span of the job carries the same UUID ({@link #JOB_UUID}), so both traces can be found by the job UUID.
	 *
	 * @param jobUuid The job UUID
	 */
	public static void addJobUuid(String jobUuid) {
		Span span = localRootSpan(Context.current());
		if (!span.isRecording() || StringUtils.isBlank(jobUuid)) {
			return;
		}
		List<String> uuids = ENQUEUED_JOBS.computeIfAbsent(span, key -> new ArrayList<>());
		synchronized (uuids) {
			uuids.add(jobUuid);
			span.setAttribute(JOB_UUIDS, List.copyOf(uuids));
		}
	}

	/**
	 * Get the span context from the trace context headers ({@code traceparent}, {@code tracestate}) of an event-bus
	 * message, see {@link #inject(DeliveryOptions)}.
	 *
	 * @param headers The message headers
	 * @return The span context, invalid if the headers contain none
	 */
	public static SpanContext extract(MultiMap headers) {
		Context context = GlobalOpenTelemetry.getPropagators().getTextMapPropagator().extract(Context.root(), headers, HEADERS);
		return Span.fromContext(context).getSpanContext();
	}

	private static boolean sameTrace(Span a, Span b) {
		return a.getSpanContext().getTraceId().equals(b.getSpanContext().getTraceId());
	}
}
