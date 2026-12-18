package com.gentics.mesh.tracing;

import static com.gentics.mesh.core.rest.job.JobStatus.COMPLETED;
import static com.gentics.mesh.test.ClientHelper.call;
import static com.gentics.mesh.test.TestSize.FULL;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import com.gentics.mesh.FieldUtil;
import com.gentics.mesh.core.rest.schema.impl.SchemaResponse;
import com.gentics.mesh.core.rest.schema.impl.SchemaUpdateRequest;
import com.gentics.mesh.json.JsonUtil;
import com.gentics.mesh.test.MeshTestSetting;
import com.gentics.mesh.test.context.AbstractMeshTest;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.instrumentation.api.instrumenter.Instrumenter;
import io.opentelemetry.instrumentation.api.instrumenter.SpanKindExtractor;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.SpanData;

/**
 * Test the traces of jobs (handover section 5.6): one trace per job, correlation with the request, which enqueued the job,
 * and the cap on the size of a migration's trace
 */
@MeshTestSetting(testSize = FULL, startServer = true)
public class BackgroundTracingTest extends AbstractMeshTest {
	@Rule
	public OpenTelemetryRule otel = OpenTelemetryRule.create();

	private int migrationMaxBatchSize;

	private int tracingMaxBatchSpans;

	private int tracingDetailedBatches;

	@Before
	public void rememberOptions() {
		migrationMaxBatchSize = options().getMigrationMaxBatchSize();
		tracingMaxBatchSpans = options().getTracingMaxBatchSpans();
		tracingDetailedBatches = options().getTracingDetailedBatches();
	}

	@After
	public void restoreOptions() {
		options().setMigrationMaxBatchSize(migrationMaxBatchSize);
		options().setTracingMaxBatchSpans(tracingMaxBatchSpans);
		options().setTracingDetailedBatches(tracingDetailedBatches);
	}

	/**
	 * Test that each job is traced in a trace of its own, with its work as children
	 */
	@Test
	public void testOneTracePerJob() {
		String first = tx(tx -> {
			return tx.jobDao().enqueueConsistencyCheck(user(), false).getUuid();
		});
		String second = tx(tx -> {
			return tx.jobDao().enqueueConsistencyCheck(user(), false).getUuid();
		});

		triggerAndWaitForAllJobs(COMPLETED);

		List<SpanData> jobs = awaitSpans("Job consistencycheck", 2);
		assertThat(jobs.stream().map(span -> span.getAttributes().get(MeshTracing.JOB_UUID)).collect(Collectors.toList()))
			.as("Job UUIDs of the job spans").containsExactlyInAnyOrder(first, second);
		assertThat(jobs).as("Job spans").allSatisfy(job -> {
			assertThat(job.getParentSpanContext().isValid()).as("Job span has a parent").isFalse();
			assertThat(job.getAttributes().get(MeshTracing.BACKGROUND)).as("Background marker").isTrue();
			assertThat(job.getAttributes().get(MeshTracing.JOB_TYPE)).as("Job type").isEqualTo("consistencycheck");
			// the transactions of the job (e.g. setting the status) are in the job's trace
			assertThat(childrenOf(job)).as("Children of the job span").isNotEmpty()
				.allSatisfy(child -> assertThat(child.getTraceId()).isEqualTo(job.getTraceId()));
		});
		assertThat(jobs.get(0).getTraceId()).as("Trace of the first job").isNotEqualTo(jobs.get(1).getTraceId());
	}

	/**
	 * Test that the request span, which enqueues a job, gets the job UUID, which the job span has as well
	 */
	@Test
	public void testRequestSpanGetsJobUuid() {
		// a server span like the agent creates it (with the local root span stored in the context)
		Instrumenter<String, Void> instrumenter = Instrumenter.<String, Void>builder(otel.getOpenTelemetry(), "test", request -> request)
			.buildInstrumenter(SpanKindExtractor.alwaysServer());
		Context requestContext = instrumenter.start(Context.root(), "POST /test");
		String jobUuid;
		try (Scope scope = requestContext.makeCurrent()) {
			jobUuid = tx(tx -> {
				return tx.jobDao().enqueueConsistencyCheck(user(), false).getUuid();
			});
		} finally {
			instrumenter.end(requestContext, "POST /test", null, null);
		}

		triggerAndWaitForAllJobs(COMPLETED);

		SpanData request = awaitSpans("POST /test", 1).get(0);
		assertThat(request.getAttributes().get(MeshTracing.JOB_UUIDS)).as("Job UUIDs of the request span").containsExactly(jobUuid);
		SpanData job = awaitSpans("Job consistencycheck", 1).get(0);
		assertThat(job.getAttributes().get(MeshTracing.JOB_UUID)).as("Job UUID of the job span").isEqualTo(jobUuid);
		assertThat(job.getTraceId()).as("Trace of the job").isNotEqualTo(request.getTraceId());
	}

	/**
	 * Test that a migration with many batches gets at most the configured number of batch spans, child spans only for the
	 * first batches, and summary spans for the other batches
	 */
	@Test
	public void testMigrationCap() {
		int maxBatchSpans = 5;
		int detailedBatches = 2;
		options().setMigrationMaxBatchSize(1);
		options().setTracingMaxBatchSpans(maxBatchSpans);
		options().setTracingDetailedBatches(detailedBatches);

		SchemaResponse schema = call(() -> client().findSchemaByUuid(tx(() -> schemaContainer("content").getUuid())));
		SchemaUpdateRequest request = JsonUtil.readValue(schema.toJson(), SchemaUpdateRequest.class);
		request.addField(FieldUtil.createStringFieldSchema("traced"));
		waitForJobs(() -> {
			call(() -> client().updateSchema(schema.getUuid(), request));
		}, COMPLETED, 1);

		SpanData job = awaitSpans("Job schema", 1).get(0);
		long batches = job.getAttributes().get(BatchTracing.COUNT);
		assertThat(batches).as("Batches of the migration").isGreaterThan(maxBatchSpans + 1);

		List<SpanData> jobTrace = otel.getSpans().stream().filter(span -> span.getTraceId().equals(job.getTraceId())).collect(Collectors.toList());
		List<SpanData> batchSpans = jobTrace.stream().filter(span -> "Migration batch".equals(span.getName()))
			.sorted(Comparator.comparingLong(SpanData::getStartEpochNanos)).collect(Collectors.toList());
		assertThat(batchSpans).as("Batch spans").hasSize(maxBatchSpans)
			.allSatisfy(span -> assertThat(span.getAttributes().get(BatchTracing.ITEMS)).isEqualTo(1L));

		List<SpanData> summaries = jobTrace.stream().filter(span -> "Migration batches".equals(span.getName())).collect(Collectors.toList());
		assertThat(summaries.stream().mapToLong(span -> span.getAttributes().get(BatchTracing.COUNT)).sum())
			.as("Batches in summary spans").isEqualTo(batches - maxBatchSpans);

		// only the first batches have child spans (the transaction of the batch)
		Set<String> detailed = batchSpans.subList(0, detailedBatches).stream().map(SpanData::getSpanId).collect(Collectors.toSet());
		Set<String> batchIds = batchSpans.stream().map(SpanData::getSpanId).collect(Collectors.toSet());
		batchIds.addAll(summaries.stream().map(SpanData::getSpanId).collect(Collectors.toSet()));
		Set<String> parentsWithChildren = jobTrace.stream().map(SpanData::getParentSpanId).filter(batchIds::contains).collect(Collectors.toSet());
		assertThat(parentsWithChildren).as("Batch spans with child spans").isEqualTo(detailed);
		assertThat(jobTrace.stream().filter(span -> "Transaction".equals(span.getName())).filter(span -> detailed.contains(span.getParentSpanId())))
			.as("Transactions of the detailed batches").hasSize(detailedBatches);
	}

	private List<SpanData> childrenOf(SpanData parent) {
		return otel.getSpans().stream().filter(span -> span.getParentSpanId().equals(parent.getSpanId())).collect(Collectors.toList());
	}

	/**
	 * Wait until the given number of spans with the given name were exported
	 * @param name span name
	 * @param count number of spans
	 * @return spans
	 */
	private List<SpanData> awaitSpans(String name, int count) {
		long end = System.currentTimeMillis() + 10_000;
		List<SpanData> spans = List.of();
		while (System.currentTimeMillis() < end) {
			spans = otel.getSpans().stream().filter(span -> name.equals(span.getName())).collect(Collectors.toList());
			if (spans.size() >= count) {
				break;
			}
			sleep(20);
		}
		assertThat(spans).as("Spans named " + name).hasSize(count);
		return spans;
	}
}
