package com.gentics.mesh.tracing;

import java.util.List;
import java.util.concurrent.Executors;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.instrumentation.api.instrumenter.Instrumenter;
import io.opentelemetry.instrumentation.api.semconv.http.HttpServerAttributesExtractor;
import io.opentelemetry.instrumentation.api.semconv.http.HttpServerAttributesGetter;
import io.opentelemetry.instrumentation.api.semconv.http.HttpServerRoute;
import io.opentelemetry.instrumentation.api.semconv.http.HttpServerRouteSource;
import io.opentelemetry.instrumentation.api.semconv.http.HttpSpanNameExtractor;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.internal.VertxBootstrap;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

/**
 * Simulation of the parts of the OpenTelemetry Java agent, which the request tracing of Mesh relies on. The tests run
 * without the agent, so this class does (in a simplified way) what the agent does:
 * <ul>
 * <li>{@link #serverSpanHandler()} starts the server span of each request (continuing a {@code traceparent}), names it
 * {@link #AGENT_ROUTE} like the agent's Vert.x Web instrumentation does for Mesh (measured, handover section 4.7), keeps
 * its context current while the handlers run synchronously on the event loop and ends it with the response.</li>
 * <li>{@link #contextPropagatingVertx()} creates a Vert.x instance, whose worker pool propagates the context from the
 * submitting thread to the task, like the agent's executor instrumentation does.</li>
 * </ul>
 * What the agent does on top of that (e.g. making the request context current again for later Netty reads) is not
 * simulated.
 */
public class AgentSimulation {
	/**
	 * Route the agent sets for all requests to the Mesh API
	 */
	public static final String AGENT_ROUTE = "/api/:apiversion";

	private static final HttpServerAttributesGetter<HttpServerRequest, HttpServerResponse> ATTRIBUTES = new HttpServerAttributesGetter<>() {
		@Override
		public String getHttpRequestMethod(HttpServerRequest request) {
			return request.method().name();
		}

		@Override
		public List<String> getHttpRequestHeader(HttpServerRequest request, String name) {
			return request.headers().getAll(name);
		}

		@Override
		public Integer getHttpResponseStatusCode(HttpServerRequest request, HttpServerResponse response, Throwable error) {
			return response != null ? response.getStatusCode() : null;
		}

		@Override
		public List<String> getHttpResponseHeader(HttpServerRequest request, HttpServerResponse response, String name) {
			return response.headers().getAll(name);
		}

		@Override
		public String getUrlScheme(HttpServerRequest request) {
			return request.scheme();
		}

		@Override
		public String getUrlPath(HttpServerRequest request) {
			return request.path();
		}

		@Override
		public String getUrlQuery(HttpServerRequest request) {
			return request.query();
		}
	};

	private static final TextMapGetter<HttpServerRequest> HEADERS = new TextMapGetter<>() {
		@Override
		public Iterable<String> keys(HttpServerRequest carrier) {
			return carrier.headers().names();
		}

		@Override
		public String get(HttpServerRequest carrier, String key) {
			return carrier != null ? carrier.getHeader(key) : null;
		}
	};

	private final Instrumenter<HttpServerRequest, HttpServerResponse> instrumenter;

	/**
	 * Create an instance, which creates the server spans with the given OpenTelemetry instance
	 * @param openTelemetry OpenTelemetry instance
	 */
	public AgentSimulation(OpenTelemetry openTelemetry) {
		instrumenter = Instrumenter
			.<HttpServerRequest, HttpServerResponse>builder(openTelemetry, "agent-simulation", HttpSpanNameExtractor.create(ATTRIBUTES))
			.addAttributesExtractor(HttpServerAttributesExtractor.create(ATTRIBUTES))
			.addContextCustomizer(HttpServerRoute.create(ATTRIBUTES))
			.buildServerInstrumenter(HEADERS);
	}

	/**
	 * Create a Vert.x instance, whose worker pools propagate the OpenTelemetry context from the submitting thread to the
	 * tasks (like the agent's executor instrumentation)
	 * @return Vert.x instance
	 */
	public static Vertx contextPropagatingVertx() {
		return VertxBootstrap.create()
			.options(new VertxOptions())
			.executorServiceFactory((threadFactory, maxConcurrency, maxPoolSize) -> Context
				.taskWrapping(Executors.newFixedThreadPool(maxPoolSize, threadFactory)))
			.init()
			.vertx();
	}

	/**
	 * Add the {@link #serverSpanHandler()} as first handler of the given router
	 * @param router router
	 */
	public void install(Router router) {
		router.route().order(Integer.MIN_VALUE).handler(serverSpanHandler());
	}

	/**
	 * Create the handler, which starts the server span
	 * @return handler
	 */
	public Handler<RoutingContext> serverSpanHandler() {
		return rc -> {
			HttpServerRequest request = rc.request();
			Context parent = Context.root();
			if (!instrumenter.shouldStart(parent, request)) {
				rc.next();
				return;
			}
			Context context = instrumenter.start(parent, request);
			// the agent's Netty instrumentation does not see Vert.x failures, so no error is passed here
			rc.addEndHandler(result -> instrumenter.end(context, request, rc.response(), null));
			try (Scope scope = context.makeCurrent()) {
				HttpServerRoute.update(context, HttpServerRouteSource.NESTED_CONTROLLER, AGENT_ROUTE);
				rc.next();
			}
		};
	}
}
