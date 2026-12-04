package com.gentics.mesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.gentics.mesh.auth.MeshAuthChainImpl;
import com.gentics.mesh.auth.MeshOAuthService;
import com.gentics.mesh.auth.handler.MeshAnonymousAuthHandler;
import com.gentics.mesh.auth.handler.MeshJWTAuthHandler;
import com.gentics.mesh.core.data.project.HibProject;
import com.gentics.mesh.core.data.user.HibUser;
import com.gentics.mesh.core.data.user.MeshAuthUser;
import com.gentics.mesh.core.db.TxAction;
import com.gentics.mesh.dagger.module.MeshModule;
import com.gentics.mesh.etc.config.HttpServerConfig;
import com.gentics.mesh.etc.config.MeshOptions;
import com.gentics.mesh.rest.InternalEndpointRoute;
import com.gentics.mesh.router.route.AbstractInternalEndpoint;
import com.gentics.mesh.router.route.AbstractProjectEndpoint;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.instrumentation.api.semconv.http.HttpServerRoute;
import io.opentelemetry.instrumentation.api.semconv.http.HttpServerRouteSource;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.impl.UserContextInternal;

/**
 * Test the request tracing at the level of the routers of Mesh (with a simulated agent, see {@link AgentSimulation}):
 * trace ID response header, route names, recorded failures, user ID, CORS.
 */
public class RequestRouterTracingTest {
	private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

	private static final String SAMPLED = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";

	private static final String NOT_SAMPLED = "00-" + TRACE_ID + "-00f067aa0ba902b7-00";

	private static final AttributeKey<String> HTTP_ROUTE = AttributeKey.stringKey("http.route");

	/**
	 * Route the agent set for a failed upload in M1 (handover section 4.7), longer than the agent's usual route
	 */
	private static final String AGENT_PARTIAL_ROUTE = "/:nodeUuid/binary/:fieldName";

	@Rule
	public OpenTelemetryRule otel = OpenTelemetryRule.create();

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private Vertx vertx;

	private MeshRouterFixture fixture;

	@Before
	public void setup() throws Exception {
		vertx = Vertx.vertx();
		fixture = new MeshRouterFixture(vertx, folder.newFolder("uploads").toPath());
		Router api = fixture.rootRouter().apiRouter().createSubRouter("test");
		api.route("/ok").handler(rc -> rc.response().end("ok"));
		api.route("/error").handler(rc -> {
			throw new IllegalStateException("Test failure");
		});

		// endpoints registered like the endpoints of Mesh
		endpoint(new AbstractInternalEndpoint("users", null, fixture.localConfigApi(), fixture.db(), fixture.options()) {
			@Override
			public void registerEndPoints() {
				InternalEndpointRoute route = createRoute();
				route.path("/:userUuid");
				route.addUriParameter("userUuid", "Test", "0a1b2c3d4e5f");
				route.method(HttpMethod.GET);
				route.description("Test");
				route.handler(rc -> rc.response().end());

				InternalEndpointRoute list = createRoute();
				list.path("/");
				list.method(HttpMethod.GET);
				list.description("Test");
				list.handler(rc -> rc.response().end());
			}

			@Override
			public String getDescription() {
				return "Test";
			}
		});
		endpoint(new AbstractProjectEndpoint("nodes", null, null, fixture.localConfigApi(), fixture.db(), fixture.options()) {
			@Override
			public void registerEndPoints() {
				InternalEndpointRoute route = createRoute();
				route.path("/:nodeUuid");
				route.addUriParameter("nodeUuid", "Test", "0a1b2c3d4e5f");
				route.method(HttpMethod.GET);
				route.description("Test");
				route.handler(rc -> {
					// what the agent did for the handler of a failed upload
					HttpServerRoute.update(Context.current(), HttpServerRouteSource.NESTED_CONTROLLER, AGENT_PARTIAL_ROUTE);
					rc.response().end();
				});
			}

			@Override
			public String getDescription() {
				return "Test";
			}
		});
		endpoint(new AbstractProjectEndpoint("webroot", null, null, fixture.localConfigApi(), fixture.db(), fixture.options()) {
			@Override
			public void registerEndPoints() {
				InternalEndpointRoute route = createRoute();
				route.pathRegex("\\/(.*)");
				route.setRAMLPath("/{path}");
				route.addUriParameter("path", "Test", "0a1b2c3d4e5f");
				route.method(HttpMethod.GET);
				route.description("Test");
				route.blockingHandler(rc -> rc.response().end(), false);
			}

			@Override
			public String getDescription() {
				return "Test";
			}
		});
		when(fixture.db().tx(any(TxAction.class))).thenReturn(mock(HibProject.class));
		fixture.rootRouter().apiRouter().projectsRouter().addProjectRouter("demo");
	}

	@After
	public void tearDown() throws Exception {
		if (fixture != null) {
			fixture.close();
		}
		vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
	}

	@Test
	public void testTraceIdHeader() throws Exception {
		agent().fixture.start();

		HttpResponse<String> response = get("/api/v2/test/ok", SAMPLED);

		assertThat(response.statusCode()).as("Status").isEqualTo(200);
		assertThat(response.headers().firstValue(MeshTracing.TRACE_ID_HEADER)).as("Trace ID header").contains(TRACE_ID);
	}

	@Test
	public void testTraceIdHeaderOnNotFound() throws Exception {
		agent().fixture.start();

		HttpResponse<String> response = get("/api/v2/doesnotexist", SAMPLED);

		assertThat(response.statusCode()).as("Status").isEqualTo(404);
		assertThat(response.headers().firstValue(MeshTracing.TRACE_ID_HEADER)).as("Trace ID header").contains(TRACE_ID);
	}

	@Test
	public void testTraceIdHeaderAndExceptionOnFailure() throws Exception {
		agent().fixture.start();

		HttpResponse<String> response = get("/api/v2/test/error", SAMPLED);

		assertThat(response.statusCode()).as("Status").isEqualTo(500);
		assertThat(response.headers().firstValue(MeshTracing.TRACE_ID_HEADER)).as("Trace ID header").contains(TRACE_ID);
		SpanData server = awaitServerSpan(span -> true);
		assertThat(server.getEvents()).as("Events of the server span").extracting(EventData::getName).contains("exception");
		assertThat(server.getEvents().get(0).getAttributes().get(AttributeKey.stringKey("exception.message"))).as("Exception message")
			.isEqualTo("Test failure");
	}

	@Test
	public void testNoTraceIdHeaderWhenNotSampled() throws Exception {
		agent().fixture.start();

		HttpResponse<String> response = get("/api/v2/test/ok", NOT_SAMPLED);

		assertThat(response.statusCode()).as("Status").isEqualTo(200);
		assertThat(response.headers().firstValue(MeshTracing.TRACE_ID_HEADER)).as("Trace ID header").isEmpty();
	}

	@Test
	public void testNoTraceIdHeaderWithoutAgent() throws Exception {
		fixture.start();

		HttpResponse<String> response = get("/api/v2/test/ok", SAMPLED);

		assertThat(response.statusCode()).as("Status").isEqualTo(200);
		assertThat(response.headers().firstValue(MeshTracing.TRACE_ID_HEADER)).as("Trace ID header").isEmpty();
	}

	/**
	 * Test that the full route template wins over the agent's route and a longer partial route of the agent
	 * @throws Exception
	 */
	@Test
	public void testProjectRouteTemplate() throws Exception {
		agent().fixture.start();

		assertThat(get("/api/v2/demo/nodes/0a1b2c3d4e5f", SAMPLED).statusCode()).as("Status").isEqualTo(200);

		assertRoute("GET /api/:apiversion/:project/nodes/:nodeUuid");
	}

	@Test
	public void testRouteTemplate() throws Exception {
		agent().fixture.start();

		assertThat(get("/api/v1/users/0a1b2c3d4e5f", SAMPLED).statusCode()).as("Status").isEqualTo(200);

		assertRoute("GET /api/:apiversion/users/:userUuid");
	}

	/**
	 * Test that a template, which is shorter than the agent's route with the API version replaced, wins over the agent's route
	 * @throws Exception
	 */
	@Test
	public void testShortRouteTemplate() throws Exception {
		agent().fixture.start();

		assertThat(get("/api/v2/users", SAMPLED).statusCode()).as("Status").isEqualTo(200);

		assertRoute("GET /api/:apiversion/users");
	}

	@Test
	public void testRegexRouteTemplate() throws Exception {
		agent().fixture.start();

		assertThat(get("/api/v2/demo/webroot/News/2015/flower.jpg", SAMPLED).statusCode()).as("Status").isEqualTo(200);

		assertRoute("GET /api/:apiversion/:project/webroot/:path");
	}

	@Test
	public void testProjectRouteWithoutEndpoint() throws Exception {
		agent().fixture.start();

		assertThat(get("/api/v2/demo/doesnotexist", SAMPLED).statusCode()).as("Status").isEqualTo(404);

		assertRoute("GET /api/:apiversion/:project");
	}

	@Test
	public void testUserId() throws Exception {
		authChainWithUser("anonymous-is-not-me", "4b1d4b0f6c3a4a0e9d4b0f6c3a4a0e9d");

		assertThat(get("/api/v2/secured", SAMPLED).statusCode()).as("Status").isEqualTo(200);

		assertThat(awaitServerSpan(span -> true).getAttributes().get(MeshTracing.USER_ID)).as("User ID")
			.isEqualTo("4b1d4b0f6c3a4a0e9d4b0f6c3a4a0e9d");
	}

	@Test
	public void testNoUserIdForAnonymous() throws Exception {
		authChainWithUser(MeshAnonymousAuthHandler.ANONYMOUS_USERNAME, "4b1d4b0f6c3a4a0e9d4b0f6c3a4a0e9d");

		assertThat(get("/api/v2/secured", SAMPLED).statusCode()).as("Status").isEqualTo(200);

		assertThat(awaitServerSpan(span -> true).getAttributes().get(MeshTracing.USER_ID)).as("User ID").isNull();
	}

	@Test
	public void testCorsAllowsTraceContextAndExposesTraceId() throws Exception {
		MeshOptions options = mock(MeshOptions.class);
		when(options.getHttpServerOptions()).thenReturn(new HttpServerConfig().setEnableCors(true).setCorsAllowedOriginPattern("*"));
		Router router = fixture.rootRouter().getRouter();
		router.route("/cors/*").order(-1).handler(MeshModule.corsHandler(options)).handler(rc -> rc.response().end());
		fixture.start();

		HttpResponse<String> preflight = fixture.send(HttpRequest.newBuilder()
			.method("OPTIONS", HttpRequest.BodyPublishers.noBody())
			.header("Origin", "https://browser.example.com")
			.header("Access-Control-Request-Method", "GET")
			.header("Access-Control-Request-Headers", "traceparent,tracestate"), "/cors/test");
		assertThat(preflight.headers().firstValue("Access-Control-Allow-Headers").orElse("").toLowerCase())
			.as("Allowed headers").contains("traceparent").contains("tracestate");

		HttpResponse<String> response = fixture.send(HttpRequest.newBuilder().GET().header("Origin", "https://browser.example.com"),
			"/cors/test");
		assertThat(response.headers().firstValue("Access-Control-Expose-Headers")).as("Exposed headers").contains(MeshTracing.TRACE_ID_HEADER);
	}

	/**
	 * Install the agent simulation
	 * @return this
	 */
	private RequestRouterTracingTest agent() {
		new AgentSimulation(otel.getOpenTelemetry()).install(fixture.rootRouter().getRouter());
		return this;
	}

	/**
	 * Secure the route /api/v2/secured with the auth chain of Mesh, where the JWT handler authenticates the given user
	 * @param username user name
	 * @param uuid user UUID
	 * @throws Exception
	 */
	private void authChainWithUser(String username, String uuid) throws Exception {
		HibUser hibUser = mock(HibUser.class);
		when(hibUser.getUsername()).thenReturn(username);
		when(hibUser.getUuid()).thenReturn(uuid);
		MeshAuthUser user = mock(MeshAuthUser.class);
		when(user.getDelegate()).thenReturn(hibUser);

		MeshJWTAuthHandler jwtHandler = mock(MeshJWTAuthHandler.class);
		doAnswer(invocation -> {
			RoutingContext rc = invocation.getArgument(0);
			((UserContextInternal) rc.userContext()).setUser(user);
			rc.next();
			return null;
		}).when(jwtHandler).handle(any(RoutingContext.class), anyBoolean());
		MeshAnonymousAuthHandler anonHandler = mock(MeshAnonymousAuthHandler.class);
		doAnswer(invocation -> {
			((RoutingContext) invocation.getArgument(0)).next();
			return null;
		}).when(anonHandler).handle(any(RoutingContext.class));

		Route route = fixture.rootRouter().apiRouter().createSubRouter("secured").route();
		new MeshAuthChainImpl(mock(MeshOAuthService.class), jwtHandler, anonHandler, fixture.options()).secure(route);
		route.handler(rc -> rc.response().end());
		agent().fixture.start();
	}

	private void endpoint(AbstractInternalEndpoint endpoint) {
		endpoint.init(vertx, fixture.storage());
		endpoint.registerEndPoints();
	}

	private HttpResponse<String> get(String path, String traceparent) throws Exception {
		return fixture.send(HttpRequest.newBuilder().GET().header("traceparent", traceparent), path);
	}

	/**
	 * Check the name and route of the server span
	 * @param name expected name
	 * @throws Exception
	 */
	private void assertRoute(String name) throws Exception {
		SpanData server = awaitServerSpan(span -> true);
		assertThat(server.getName()).as("Name of the server span").isEqualTo(name);
		assertThat(server.getAttributes().get(HTTP_ROUTE)).as("Route of the server span").isEqualTo(name.substring(name.indexOf(' ') + 1));
	}

	/**
	 * Wait for the server span (it ends after the response was sent)
	 * @param filter filter
	 * @return server span
	 * @throws Exception
	 */
	private SpanData awaitServerSpan(Predicate<SpanData> filter) throws Exception {
		long end = System.currentTimeMillis() + 10_000;
		while (System.currentTimeMillis() < end) {
			List<SpanData> spans = otel.getSpans();
			Optional<SpanData> server = spans.stream().filter(span -> span.getKind() == SpanKind.SERVER).filter(filter).findFirst();
			if (server.isPresent()) {
				return server.get();
			}
			Thread.sleep(20);
		}
		throw new AssertionError("No server span found in " + otel.getSpans());
	}
}
