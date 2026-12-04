package com.gentics.mesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import com.gentics.mesh.verticle.AbstractJobVerticle;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.reactivex.Completable;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.ThreadingModel;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.Message;

/**
 * Test that the work of the job worker does not run in the trace of the request, which triggered it (handover section
 * 4.7: with the agent, a whole schema migration ended up in the trace of the request, which enqueued the job).
 */
public class JobContextLeakTest {
	private static final String ADDRESS = "test.job.worker";

	@Rule
	public OpenTelemetryRule otel = OpenTelemetryRule.create();

	private Vertx vertx;

	@Before
	public void setup() {
		vertx = AgentSimulation.contextPropagatingVertx();
	}

	@After
	public void tearDown() throws Exception {
		vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
	}

	/**
	 * Trigger the job worker in the context of a request and check the context of the job action
	 * @throws Exception
	 */
	@Test
	public void testJobDoesNotRunInRequestTrace() throws Exception {
		CompletableFuture<String> jobTrace = new CompletableFuture<>();
		CompletableFuture<String> actionTrace = new CompletableFuture<>();
		AbstractJobVerticle verticle = new AbstractJobVerticle() {
			@Override
			public String getJobAdress() {
				return ADDRESS;
			}

			@Override
			public String getLockName() {
				return "test.job.lock";
			}

			@Override
			public Completable executeJob(Message<Object> message) {
				jobTrace.complete(Span.current().getSpanContext().getTraceId());
				return Completable.fromRunnable(() -> actionTrace.complete(Span.current().getSpanContext().getTraceId()));
			}
		};
		// the job worker is deployed as worker verticle (CoreVerticleLoader)
		vertx.deployVerticle(verticle, new DeploymentOptions().setThreadingModel(ThreadingModel.WORKER))
			.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

		Span request = otel.getOpenTelemetry().getTracer("test").spanBuilder("request").startSpan();
		try (Scope scope = request.makeCurrent()) {
			vertx.eventBus().publish(ADDRESS, null);
		} finally {
			request.end();
		}

		String requestTrace = request.getSpanContext().getTraceId();
		assertThat(jobTrace.get(10, TimeUnit.SECONDS)).as("Trace when the job is executed").isNotEqualTo(requestTrace);
		assertThat(actionTrace.get(10, TimeUnit.SECONDS)).as("Trace of the job action").isNotEqualTo(requestTrace);
	}
}
