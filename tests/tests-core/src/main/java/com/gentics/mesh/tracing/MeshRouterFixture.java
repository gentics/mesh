package com.gentics.mesh.tracing;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import com.gentics.mesh.auth.MeshAuthChain;
import com.gentics.mesh.core.db.Database;
import com.gentics.mesh.core.endpoint.admin.LocalConfigApi;
import com.gentics.mesh.core.rest.admin.localconfig.LocalConfigModel;
import com.gentics.mesh.dagger.module.MeshModule;
import com.gentics.mesh.etc.config.HttpServerConfig;
import com.gentics.mesh.etc.config.MeshOptions;
import com.gentics.mesh.etc.config.MeshUploadOptions;
import com.gentics.mesh.handler.VersionHandlerImpl;
import com.gentics.mesh.monitor.liveness.LivenessManager;
import com.gentics.mesh.router.RootRouterImpl;
import com.gentics.mesh.router.RouterStorage;

import io.reactivex.Single;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.handler.BodyHandler;

/**
 * The routers of Mesh ({@link RootRouterImpl} with the API, projects and plugin routers) with mocked storage, database
 * and options, served by a Vert.x HTTP server. Used to test the request tracing at the level of the Vert.x handlers.
 */
public class MeshRouterFixture implements AutoCloseable {
	private final Vertx vertx;

	private final MeshOptions options;

	private final Database db;

	private final LocalConfigApi localConfigApi;

	private final RouterStorage storage;

	private final RootRouterImpl rootRouter;

	private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();

	private HttpServer server;

	/**
	 * Create the routers
	 * @param vertx Vert.x instance
	 * @param uploadDir directory for uploads
	 */
	public MeshRouterFixture(Vertx vertx, Path uploadDir) {
		this.vertx = vertx;
		options = mock(MeshOptions.class);
		when(options.getHttpServerOptions()).thenReturn(new HttpServerConfig());
		when(options.getUploadOptions()).thenReturn(new MeshUploadOptions().setTempDirectory(uploadDir.toString()));

		db = mock(Database.class);
		localConfigApi = mock(LocalConfigApi.class);
		when(localConfigApi.getActiveConfig()).thenReturn(Single.just(new LocalConfigModel()));

		BodyHandler bodyHandler = MeshModule.bodyHandler(options);
		storage = mock(RouterStorage.class);
		when(storage.getVersionHandler()).thenReturn(new VersionHandlerImpl());
		when(storage.getBodyHandler()).thenReturn(bodyHandler);
		when(storage.getAuthChain()).thenReturn(mock(MeshAuthChain.class));
		when(storage.getDb()).thenReturn(db);
		when(storage.getLocalConfigApi()).thenReturn(localConfigApi);

		rootRouter = new RootRouterImpl(vertx, storage, options, mock(LivenessManager.class));
		when(storage.root()).thenReturn(rootRouter);
	}

	/**
	 * Start the HTTP server
	 * @return this instance
	 * @throws Exception
	 */
	public MeshRouterFixture start() throws Exception {
		server = vertx.createHttpServer().requestHandler(rootRouter.getRouter()).listen(0).toCompletionStage().toCompletableFuture()
			.get(10, TimeUnit.SECONDS);
		return this;
	}

	/**
	 * Send the request (path relative to the server) and return the response
	 * @param request request builder
	 * @param path path
	 * @return response
	 * @throws Exception
	 */
	public HttpResponse<String> send(HttpRequest.Builder request, String path) throws Exception {
		return client.send(request.uri(uri(path)).timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
	}

	/**
	 * Get the URI for the path
	 * @param path path
	 * @return URI
	 */
	public URI uri(String path) {
		return URI.create("http://localhost:" + server.actualPort() + path);
	}

	/**
	 * Get the HTTP client
	 * @return client
	 */
	public HttpClient client() {
		return client;
	}

	public MeshOptions options() {
		return options;
	}

	public Database db() {
		return db;
	}

	public LocalConfigApi localConfigApi() {
		return localConfigApi;
	}

	public RouterStorage storage() {
		return storage;
	}

	public RootRouterImpl rootRouter() {
		return rootRouter;
	}

	@Override
	public void close() throws Exception {
		if (server != null) {
			server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
		}
	}
}
