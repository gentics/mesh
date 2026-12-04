package com.gentics.mesh.tracing.e2e;

import static com.gentics.mesh.core.rest.job.JobStatus.COMPLETED;
import static com.gentics.mesh.test.ElasticsearchTestMode.CONTAINER_ES8;
import static com.gentics.mesh.test.TestDataProvider.PROJECT_NAME;
import static com.gentics.mesh.test.TestSize.FULL;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.gentics.mesh.FieldUtil;
import com.gentics.mesh.core.rest.schema.impl.SchemaUpdateRequest;
import com.gentics.mesh.json.JsonUtil;
import com.gentics.mesh.test.MeshTestSetting;
import com.gentics.mesh.test.context.AbstractMeshTest;
import com.gentics.mesh.tracing.BatchTracing;
import com.gentics.mesh.tracing.MeshTracing;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.vertx.core.json.JsonObject;

/**
 * Test the traces of background work (jobs, index sync, search bulks) with the real OpenTelemetry Java agent, configured
 * like the Mesh image (sampler <code>gentics_mesh</code> of the Mesh extension), and Elasticsearch 8. Runs only in the
 * surefire execution "tracing-tests" of the HSQLDB connector.
 */
@MeshTestSetting(elasticsearch = CONTAINER_ES8, testSize = FULL, startServer = true)
public class BackgroundTracingE2ETest extends AbstractMeshTest {
	public final static long BACKGROUND_TIMEOUT_MS = 60_000;

	public final static AttributeKey<Boolean> INDEX_SYNC = AttributeKey.booleanKey("mesh.index_sync");

	private String token;

	private int migrationMaxBatchSize;

	private int tracingMaxBatchSpans;

	private int tracingDetailedBatches;

	@Before
	public void setup() throws Exception {
		migrationMaxBatchSize = options().getMigrationMaxBatchSize();
		tracingMaxBatchSpans = options().getTracingMaxBatchSpans();
		tracingDetailedBatches = options().getTracingDetailedBatches();
		token = RawHttp.login(port(), user().getUsername(), data().getUserInfo().getPassword());
		ExportedSpans.resetWhenQuiet(1_000);
	}

	@After
	public void tearDown() {
		options().setMigrationMaxBatchSize(migrationMaxBatchSize);
		options().setTracingMaxBatchSpans(tracingMaxBatchSpans);
		options().setTracingDetailedBatches(tracingDetailedBatches);
		ExportedSpans.reset();
	}

	/**
	 * Test that a schema migration gets a trace of its own, which is correlated with the request by the job UUID, and
	 * whose size is capped: at most the configured number of batch spans, child spans only for the first batches, summary
	 * spans for the other batches (M-R4, M-R10)
	 * @throws Exception
	 */
	@Test
	public void testSchemaMigration() throws Exception {
		int maxBatchSpans = 3;
		options().setMigrationMaxBatchSize(1);
		options().setTracingMaxBatchSpans(maxBatchSpans);
		options().setTracingDetailedBatches(1);

		String schemaUuid = tx(() -> schemaContainer("content").getUuid());
		RawHttp.Response schema = RawHttp.get(port(), "/api/v2/schemas/" + schemaUuid, RawHttp.auth(token));
		SchemaUpdateRequest update = JsonUtil.readValue(schema.body(), SchemaUpdateRequest.class);
		update.addField(FieldUtil.createStringFieldSchema("traced"));
		RawHttp.Response response = runWithJob(() -> RawHttp.json(port(), "POST", "/api/v2/schemas/" + schemaUuid, update.toJson(), RawHttp.auth(token)));

		SpanData request = ExportedSpans.assertServerRooted(ExportedSpans.trace(response.header(MeshTracing.TRACE_ID_HEADER)));
		assertThat(request.getName()).as("Name of the request span").isEqualTo("POST /api/:apiversion/schemas/:schemaUuid");
		List<String> jobUuids = request.getAttributes().get(MeshTracing.JOB_UUIDS);
		assertThat(jobUuids).as("Job UUIDs of the request span").hasSize(1);

		SpanData job = ExportedSpans.awaitSpans("Job schema", 1, BACKGROUND_TIMEOUT_MS).get(0);
		List<SpanData> jobTrace = ExportedSpans.trace(job.getTraceId());
		assertThat(ExportedSpans.assertRooted(jobTrace)).as("Root of the job trace").isEqualTo(job);
		assertThat(job.getTraceId()).as("Trace of the job").isNotEqualTo(request.getTraceId());
		assertThat(job.getAttributes().get(MeshTracing.JOB_UUID)).as("Job UUID of the job span").isEqualTo(jobUuids.get(0));
		assertThat(job.getAttributes().get(MeshTracing.BACKGROUND)).as("Background marker").isTrue();
		assertThat(job.getAttributes().get(MeshTracing.JOB_TYPE)).as("Job type").isEqualTo("schema");

		long batches = job.getAttributes().get(BatchTracing.COUNT);
		assertThat(batches).as("Batches of the migration").isGreaterThan(maxBatchSpans + 1);
		List<SpanData> batchSpans = ExportedSpans.named(jobTrace, "Migration batch").stream()
			.sorted(Comparator.comparingLong(SpanData::getStartEpochNanos)).collect(Collectors.toList());
		assertThat(batchSpans).as("Batch spans").hasSize(maxBatchSpans);
		List<SpanData> firstBatch = ExportedSpans.descendants(jobTrace, batchSpans.get(0));
		assertThat(firstBatch).as("Spans of the first (detailed) batch").extracting(SpanData::getName).contains("Transaction");
		assertThat(firstBatch).as("JDBC spans of the first batch").anyMatch(span -> span.getKind() == SpanKind.CLIENT);
		assertThat(batchSpans.subList(1, maxBatchSpans)).as("Other batch spans")
			.allSatisfy(span -> assertThat(ExportedSpans.children(jobTrace, span)).as("Children of " + span).isEmpty());

		List<SpanData> summaries = ExportedSpans.named(jobTrace, "Migration batches");
		assertThat(summaries).as("Summary spans").isNotEmpty()
			.allSatisfy(span -> assertThat(ExportedSpans.children(jobTrace, span)).as("Children of " + span).isEmpty());
		assertThat(summaries.stream().mapToLong(span -> span.getAttributes().get(BatchTracing.COUNT)).sum())
			.as("Batches in summary spans").isEqualTo(batches - maxBatchSpans);

		assertThat(ExportedSpans.trace(ExportedSpans.all(), request.getTraceId())).as("Spans of the request trace").extracting(SpanData::getName)
			.doesNotContain("Migration batch", "Migration batches");
	}

	/**
	 * Test that a branch migration gets a trace of its own (M-R4)
	 * @throws Exception
	 */
	@Test
	public void testBranchMigration() throws Exception {
		RawHttp.Response response = runWithJob(() -> RawHttp.json(port(), "POST", "/api/v2/" + PROJECT_NAME + "/branches",
			new JsonObject().put("name", "tracing-e2e").encode(), RawHttp.auth(token)));

		SpanData request = ExportedSpans.assertServerRooted(ExportedSpans.trace(response.header(MeshTracing.TRACE_ID_HEADER)));
		assertThat(request.getName()).as("Name of the request span").isEqualTo("POST /api/:apiversion/:project/branches");
		SpanData job = ExportedSpans.awaitSpans("Job branch", 1, BACKGROUND_TIMEOUT_MS).get(0);
		assertThat(ExportedSpans.assertRooted(ExportedSpans.trace(job.getTraceId()))).as("Root of the job trace").isEqualTo(job);
		assertThat(job.getTraceId()).as("Trace of the job").isNotEqualTo(request.getTraceId());
		assertThat(request.getAttributes().get(MeshTracing.JOB_UUIDS)).as("Job UUIDs of the request span")
			.containsExactly(job.getAttributes().get(MeshTracing.JOB_UUID));
	}

	/**
	 * Test that a full index sync gets one trace, linked to the request, which invoked it, and that the bulk requests of
	 * the sync are not traced as search bulks (M-R4)
	 * @throws Exception
	 */
	@Test
	public void testIndexSync() throws Exception {
		grantAdmin();
		RawHttp.Response response = RawHttp.request(port(), "POST", "/api/v2/search/sync", null, RawHttp.auth(token));
		assertThat(response.status()).as("Status: " + response.body()).isEqualTo(200);
		String requestTraceId = response.header(MeshTracing.TRACE_ID_HEADER);
		SpanData request = ExportedSpans.assertServerRooted(ExportedSpans.trace(requestTraceId));
		assertThat(request.getName()).as("Name of the request span").isEqualTo("POST /api/:apiversion/search/sync");
		assertThat(request.getAttributes().get(INDEX_SYNC)).as("Index sync marker").isTrue();

		SpanData sync = ExportedSpans.awaitSpans("Index sync", 1, BACKGROUND_TIMEOUT_MS).get(0);
		assertThat(ExportedSpans.named(ExportedSpans.all(), "Index sync")).as("Index sync spans").hasSize(1);
		List<SpanData> syncTrace = ExportedSpans.trace(sync.getTraceId());
		assertThat(ExportedSpans.assertRooted(syncTrace)).as("Root of the sync trace").isEqualTo(sync);
		assertThat(sync.getAttributes().get(MeshTracing.BACKGROUND)).as("Background marker").isTrue();
		assertThat(sync.getTraceId()).as("Trace of the sync").isNotEqualTo(requestTraceId);
		assertThat(sync.getLinks()).as("Links of the sync span").extracting(link -> link.getSpanContext().getTraceId()).containsExactly(requestTraceId);
		assertThat(ExportedSpans.children(syncTrace, sync)).as("Children of the sync span").extracting(SpanData::getName)
			.anyMatch(name -> name.startsWith("Index sync "));

		Thread.sleep(2_000);
		assertThat(ExportedSpans.named(ExportedSpans.all(), "Search bulk")).as("Search bulks linked to the sync request")
			.noneMatch(bulk -> bulk.getLinks().stream().anyMatch(link -> link.getSpanContext().getTraceId().equals(requestTraceId)));
	}

	/**
	 * Test that the bulk request to Elasticsearch caused by a node update gets a trace of its own with a link to the
	 * event dispatch of the request (M-R4)
	 * @throws Exception
	 */
	@Test
	public void testSearchBulk() throws Exception {
		String version = tx(tx -> {
			return tx.contentDao().getFieldContainer(tx.nodeDao().findByUuidGlobal(contentUuid()), "en").getVersion().toString();
		});
		JsonObject update = new JsonObject().put("language", "en").put("version", version).put("fields", new JsonObject().put("teaser", "Traced"));
		RawHttp.Response response = RawHttp.json(port(), "POST", "/api/v2/" + PROJECT_NAME + "/nodes/" + contentUuid(), update.encode(), RawHttp.auth(token));
		assertThat(response.status()).as("Status: " + response.body()).isEqualTo(200);
		List<SpanData> requestTrace = ExportedSpans.trace(response.header(MeshTracing.TRACE_ID_HEADER));
		ExportedSpans.assertServerRooted(requestTrace);
		List<SpanData> dispatch = ExportedSpans.named(requestTrace, "Dispatch events");
		assertThat(dispatch).as("Event dispatch of the request").hasSize(1);

		AtomicReference<LinkData> linkToRequest = new AtomicReference<>();
		SpanData bulk = ExportedSpans.await("Search bulk linked to the update", span -> "Search bulk".equals(span.getName())
			&& span.getLinks().stream().filter(link -> link.getSpanContext().getTraceId().equals(dispatch.get(0).getTraceId()))
				.peek(linkToRequest::set).findAny().isPresent(), BACKGROUND_TIMEOUT_MS);
		assertThat(linkToRequest.get().getSpanContext().getSpanId()).as("Linked span").isEqualTo(dispatch.get(0).getSpanId());
		assertThat(bulk.getAttributes().get(MeshTracing.BACKGROUND)).as("Background marker").isTrue();
		assertThat(bulk.getAttributes().get(AttributeKey.longKey("mesh.search.requests"))).as("Requests in the bulk").isPositive();

		List<SpanData> bulkTrace = ExportedSpans.trace(bulk.getTraceId());
		assertThat(ExportedSpans.assertRooted(bulkTrace)).as("Root of the bulk trace").isEqualTo(bulk);
		assertThat(ExportedSpans.children(bulkTrace, bulk)).as("Request to Elasticsearch").anyMatch(span -> span.getKind() == SpanKind.CLIENT);
	}

	/**
	 * Run the action, which enqueues one job, and wait until the job is completed
	 * @param action action
	 * @return response of the action
	 */
	private RawHttp.Response runWithJob(Supplier<RawHttp.Response> action) {
		AtomicReference<RawHttp.Response> response = new AtomicReference<>();
		waitForJobs(() -> {
			response.set(action.get());
			assertThat(response.get().status()).as("Status: " + response.get().body()).isIn(200, 201);
		}, COMPLETED, 1);
		return response.get();
	}
}
