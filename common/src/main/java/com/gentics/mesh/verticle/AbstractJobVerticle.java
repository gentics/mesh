package com.gentics.mesh.verticle;

import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.reactivex.Completable;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.json.JsonObject;
import io.vertx.core.shareddata.Lock;
import io.vertx.reactivex.RxHelper;

/**
 * Basic implementation for a job verticle. These kinds of verticles can be used to process specific tasks in a modular fashion. Jobs can be triggered via a
 * specified eventbus address. Each job action is executed synchronously thus a global lock needs to be acquired for each action.
 * 
 * Although the jobs are running in a worker pool thread, the verticle itself is not a worker verticle (any more), because if it were, this would cause eventbus messages,
 * which are published during the job execution (e.g. "node.updated" during a node migration) to not call the handlers immediately (e.g. causing the updated node to be indexed in ES), but would cause
 * all events to be stored in memory and published after the job execution. This causes both an increased memory consumption and delayed index synchronization.
 */
public abstract class AbstractJobVerticle extends AbstractVerticle {

	public static final Logger log = LoggerFactory.getLogger(AbstractJobVerticle.class);

	public static final String STATUS_ACCEPTED = "accepted";

	public static final String STATUS_REJECTED = "rejected";

	protected boolean stopped = false;

	protected MessageConsumer<Object> jobConsumer;

	@Override
	public void start() throws Exception {
		if (log.isDebugEnabled()) {
			log.debug("Starting verticle {" + getClass().getName() + "}");
		}
		stopped = false;
		registerJobHandler();
		super.start();

	}

	private void registerJobHandler() {
		jobConsumer = vertx.eventBus().consumer(getJobAdress(), message -> {
			// The OpenTelemetry agent propagates the context of the sender (e.g. the request, which enqueued a job) to this
			// consumer. The jobs are not part of that trace (they start traces of their own), so start from the root context.
			try (Scope scope = Context.root().makeCurrent()) {
				// execute blocking, because the verticle itself is not a worker verticle (any more)
				vertx.executeBlocking(() -> {
					invokeJobAction(message);
					return null;
				}).andThen(rh -> {
					if (rh.failed()) {
						log.error(messageToString(message));
					}
				});
			}
		});
	}

	/**
	 * Name of the eventbus address which can be used to trigger the job.
	 * 
	 * @return
	 */
	public abstract String getJobAdress();

	/**
	 * Name of the lock that is used to synchronize execution.
	 * 
	 * @return
	 */
	public abstract String getLockName();

	/**
	 * Action which is being invoked.
	 * 
	 * @param message
	 */
	public void invokeJobAction(Message<Object> message) {
		log.info("Got job processing request. Getting lock to execute the request.");
		Completable job = stopped ? Completable.error(new Throwable("Processing was stopped.")) : executeJob(message);
		executeLocked(job, message);
	}

	/**
	 * Invoke actual job execution code.
	 * 
	 * @param message
	 * @return
	 */
	public abstract Completable executeJob(Message<Object> message);

	@Override
	public void stop() throws Exception {
		stopped = true;
		if (jobConsumer != null) {
			jobConsumer.unregister();
		}
	}

	/**
	 * Acquire a cluster wide exclusive lock. By default the method will try to acquire the lock within 10s. The errorAction is invoked if the lock could not be
	 * acquired by then.
	 * 
	 * @param action
	 *            Completable action which will be invoked when the lock has been obtained
	 * @param message
	 */
	protected void executeLocked(Completable action, Message<Object> message) {
		String lockName = getLockName();
		try {
			vertx.sharedData().getLockWithTimeout(lockName, 1000).andThen(rh -> {
				if (rh.failed()) {
					Throwable cause = rh.cause();
					log.error("Error while acquiring global lock {" + lockName + "}", cause);
					if (message != null) {
						message.reply(new JsonObject().put("status", STATUS_REJECTED));
					}
				} else if (stopped) {
					Optional.ofNullable(rh.result()).ifPresent(Lock::release);
					log.warn("Not executing locked action, because processing was stopped");
					if (message != null) {
						message.reply(new JsonObject().put("status", STATUS_REJECTED));
					}
				} else {
					Lock lock = rh.result();
					if (message != null) {
						message.reply(new JsonObject().put("status", STATUS_ACCEPTED));
					}
					action.doOnDispose(() -> {
						log.trace("Releasing lock {" + lockName + "}");
						lock.release();
					}).doFinally(() -> {
						log.trace("Releasing lock {" + lockName + "}");
						lock.release();
					}).subscribeOn(RxHelper.blockingScheduler(vertx)).subscribe(() -> {
						log.trace("Action completed");
					}, error -> {
						log.error("Error while executing locked action", error);
					});
				}
			});
		} catch (Exception e) {
			log.error("Error while waiting for global lock {" + lockName + "}", e);
		}
	}

	private static final String messageToString(Message<Object> message) {
		return Optional.ofNullable(message).map(msg -> {
			StringBuffer sb = new StringBuffer();
			sb.append("FROM: ").append(msg.address());
			if (StringUtils.isNotBlank(msg.replyAddress())) {
				sb.append(", REPLY TO: ").append(msg.replyAddress());
			}
			if (msg.body() != null) {
				sb.append(", BODY: ").append(msg.body().toString());
			} else {
				sb.append(", NO BODY");
			}
			return sb.toString();
		}).orElse("Message is NULL");
	}
}
