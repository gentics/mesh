package com.gentics.mesh.rest.impl;

import static com.gentics.mesh.core.rest.error.Errors.error;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.module.jsonSchema.JsonSchema;
import com.gentics.mesh.core.db.Database;
import com.gentics.mesh.core.endpoint.admin.LocalConfigApi;
import com.gentics.mesh.core.rest.MeshEvent;
import com.gentics.mesh.json.JsonUtil;
import com.gentics.mesh.rest.InternalEndpointRoute;
import com.gentics.mesh.tracing.MeshTracing;

import io.netty.handler.codec.http.HttpResponseStatus;
import io.vertx.core.Handler;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.PlatformHandler;

/**
 * @see InternalEndpointRoute
 */
public class InternalEndpointRouteImpl extends com.gentics.vertx.openapi.metadata.InternalEndpointRouteImpl implements InternalEndpointRoute {

	protected Set<MeshEvent> events = new HashSet<>();

	/**
	 * Part of the route template between the API version and the path of the route, null if the route is not named
	 */
	private final String routePrefix;

	/**
	 * Path of the route in the route template, determined on the first request
	 */
	private volatile String routePath;

	/**
	 * Create a new endpoint wrapper using the provided router to create the wrapped
	 * route instance.
	 *
	 * @param router
	 * @param localConfigApi
	 * @param db
	 */
	public InternalEndpointRouteImpl(Router router, LocalConfigApi localConfigApi, Database db) {
		this(router, localConfigApi, db, null);
	}

	/**
	 * Create a new endpoint wrapper using the provided router to create the wrapped
	 * route instance.
	 *
	 * @param router
	 * @param localConfigApi
	 * @param db
	 * @param routePrefix
	 *            Part of the route template between the API version and the path of the route (e.g. <code>/:project/nodes</code>),
	 *            used to set the route of the request in its server span. Null to leave the route unchanged.
	 */
	public InternalEndpointRouteImpl(Router router, LocalConfigApi localConfigApi, Database db, String routePrefix) {
		super(router);
		this.routePrefix = routePrefix;
		setInsecure(false);
		if (routePrefix != null) {
			// A platform handler, since Vert.x requires platform handlers (like the ReadOnlyHandler) before user handlers
			route.handler((PlatformHandler) this::updateRoute);
		}
		ReadOnlyHandler readOnlyHandler = new ReadOnlyHandler(localConfigApi, db);
		route.handler(readOnlyHandler);
	}

	@Override
	@Deprecated
	public InternalEndpointRoute blockingHandler(Handler<RoutingContext> requestHandler) {
		return blockingHandler(requestHandler, true);
	}

	@Override
	public InternalEndpointRoute blockingHandler(Handler<RoutingContext> requestHandler, boolean ordered) {
		// Keeps the tracing context of the request, also when the request waits in the queue of ordered blocking handlers
		route.handler(MeshTracing.blockingHandler(requestHandler, ordered));
		return this;
	}

	/**
	 * Set the route template (e.g. <code>/api/:apiversion/:project/nodes/:nodeUuid</code>) as route of the request in its server span.
	 *
	 * @param rc
	 */
	private void updateRoute(RoutingContext rc) {
		if (MeshTracing.requestSpan(rc).isRecording()) {
			MeshTracing.updateRoute(rc, MeshTracing.API_ROUTE + routePrefix + getRoutePath());
		}
		rc.next();
	}

	/**
	 * Get the path of the route for the route template. For routes with a regular expression, this is the RAML path with the
	 * parameters in the notation of the path routes.
	 *
	 * @return path
	 */
	private String getRoutePath() {
		if (routePath == null) {
			String path = getPath();
			if (path == null && getRamlPath() != null) {
				path = getRamlPath().replaceAll("\\{([^}/]+)\\}", ":$1");
			}
			routePath = path == null || "/".equals(path) ? "" : path;
		}
		return routePath;
	}

	@Override
	protected String getJsonSchema(JsonSchema schema) {
		return JsonUtil.getJsonSchema(schema);
	}

	@Override
	protected JsonSchema getJsonSchemaObject(Class<?> clazz) {
		return JsonUtil.getJsonSchemaObject(clazz);
	}

	@Override
	public InternalEndpointRoute events(MeshEvent... events) {
		this.events.addAll(Arrays.asList(events));
		return this;
	}

	@Override
	public InternalEndpointRoute setInsecure(boolean insecure) {
		if (insecure) {
			setSecuritySchemes(Collections.emptyList());
		} else {
			setSecuritySchemes(Collections.singletonList("bearerAuth"));
		}
		return this;
	}

	private class ReadOnlyHandler implements PlatformHandler {

		private final LocalConfigApi localConfigApi;
		private final Database db;

		public ReadOnlyHandler(LocalConfigApi localConfigApi, Database db) {
			this.localConfigApi = localConfigApi;
			this.db = db;
		}

		@Override
		public void handle(RoutingContext rc) {
			if (!isMutating()) {
				rc.next();
			} else {
				if (db.isReadOnly(true)) {
					rc.fail(error(HttpResponseStatus.METHOD_NOT_ALLOWED, "error_readonly_mode"));
				}
				localConfigApi.getActiveConfig().subscribe(config -> {
					if (config.isReadOnly()) {
						rc.fail(error(HttpResponseStatus.METHOD_NOT_ALLOWED, "error_readonly_mode"));
					} else {
						rc.next();
					}
				});
			}
		}
	}
}
