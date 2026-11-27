package com.gentics.mesh.context;

import com.gentics.mesh.core.data.user.HibUser;
import com.gentics.mesh.core.rest.common.RestModel;
import com.gentics.mesh.core.rest.error.GenericRestException;
import com.gentics.mesh.etc.config.HttpServerConfig;
import com.gentics.mesh.tracing.MeshTracing;

import io.netty.handler.codec.http.HttpResponseStatus;
import io.vertx.core.AsyncResult;
import io.vertx.core.Handler;

/**
 * Abstract class for internal action context.
 */
public abstract class AbstractInternalActionContext extends AbstractActionContext implements InternalActionContext {

	private static final String SKIP_LOCK_DATA_KEY = "SKIP_LOCK";

	/**
	 * Field which will store the body model.
	 */
	private Object bodyModel = null;

	/**
	 * Get the {@link HttpServerConfig} instance.
	 * 
	 * @return
	 */
	protected abstract HttpServerConfig getHttpServerConfig();

	@Override
	public void send(RestModel restModel, HttpResponseStatus status) {
		MeshTracing.inSpan("Send response", () -> {
			send(restModel.toJson(isMinify(getHttpServerConfig())), status);
			return null;
		});
	}

	@Override
	public <T> Handler<AsyncResult<T>> errorHandler() {
		Handler<AsyncResult<T>> handler = t -> {
			if (t.failed()) {
				fail(t.cause());
			}
		};
		return handler;
	}

	@Override
	public void setBody(Object model) {
		this.bodyModel = model;
	}

	@SuppressWarnings("unchecked")
	@Override
	public <T> T fromJson(Class<?> classOfT, boolean nullable) throws GenericRestException {
		if (bodyModel != null) {
			return (T) bodyModel;
		}
		return super.fromJson(classOfT, nullable);
	}

	@Override
	public boolean isSkipWriteLock() {
		return this.data().containsKey(SKIP_LOCK_DATA_KEY);
	}

	@Override
	public InternalActionContext skipWriteLock() {
		this.data().put(SKIP_LOCK_DATA_KEY, true);
		return this;
	}

	@Override
	public boolean isAdmin() {
		HibUser user = getUser();
		if (user == null) {
			return false;
		}
		return user.isAdmin();
	}

}
