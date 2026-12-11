package com.gentics.mesh.tracing;

import static com.gentics.mesh.test.ClientHelper.call;
import static com.gentics.mesh.test.TestDataProvider.PROJECT_NAME;
import static com.gentics.mesh.test.TestSize.FULL;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.io.IOUtils;
import org.junit.Rule;
import org.junit.Test;

import com.gentics.mesh.core.data.node.HibNode;
import com.gentics.mesh.core.data.user.MeshAuthUser;
import com.gentics.mesh.core.rest.node.NodeResponse;
import com.gentics.mesh.core.rest.user.UserUpdateRequest;
import com.gentics.mesh.parameter.impl.ImageManipulationParametersImpl;
import com.gentics.mesh.rest.client.MeshBinaryResponse;
import com.gentics.mesh.test.MeshTestSetting;
import com.gentics.mesh.test.context.AbstractMeshTest;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit4.OpenTelemetryRule;
import io.opentelemetry.sdk.trace.data.SpanData;

/**
 * Test the spans, which Mesh creates for the parts of a request without I/O (handover section 4.4). Without the agent,
 * there is no server span, so these spans are roots here.
 */
@MeshTestSetting(testSize = FULL, startServer = true, synchronizeWrites = true)
public class RequestSpansTest extends AbstractMeshTest {
	@Rule
	public OpenTelemetryRule otel = OpenTelemetryRule.create();

	@Test
	public void testUpdate() throws Exception {
		call(() -> client().updateUser(userUuid(), new UserUpdateRequest().setFirstname("Traced")));

		awaitSpans("Worker queue", "Authenticate", "Wait for write lock", "Transaction", "Transform to REST", "Dispatch events", "Send response");
		// the test context switches ordered blocking handlers off (MeshTestContext)
		boolean ordered = options().getVertxOptions().isOrderedBlockingHandlers();
		assertThat(spans("Worker queue")).as("Worker queue spans")
			.anySatisfy(span -> assertThat(span.getAttributes().get(MeshTracing.WORKER_ORDERED)).isEqualTo(ordered));
		assertThat(spans("Authenticate")).as("Authenticate spans")
			.anySatisfy(span -> assertThat(span.getAttributes().get(MeshTracing.AUTH_METHOD)).isEqualTo("jwt"));
		assertThat(spans("Dispatch events")).as("Dispatch spans")
			.anySatisfy(span -> assertThat(span.getAttributes().get(AttributeKey.longKey("mesh.events.count"))).isPositive());
		// the user is loaded in a transaction, which is a child of the authentication span
		SpanData authenticate = spans("Authenticate").get(0);
		assertThat(spans("Transaction")).as("Transaction spans")
			.anySatisfy(span -> assertThat(span.getParentSpanId()).isEqualTo(authenticate.getSpanId()));
	}

	@Test
	public void testReadNode() throws Exception {
		call(() -> client().findNodeByUuid(PROJECT_NAME, contentUuid()));

		awaitSpans("Load project", "Worker queue", "Transaction", "Transform to REST", "Send response");
		assertThat(spans("Worker queue")).as("Worker queue spans")
			.anySatisfy(span -> assertThat(span.getAttributes().get(MeshTracing.WORKER_ORDERED)).isFalse());
	}

	@Test
	public void testUploadAndResize() throws Exception {
		HibNode node = tx(() -> content());
		NodeResponse response = uploadImage(node, "en", "image");

		MeshBinaryResponse download = call(() -> client().downloadBinaryField(PROJECT_NAME, response.getUuid(), "en", "image",
			new ImageManipulationParametersImpl().setWidth(100)));
		IOUtils.toByteArray(download.getStream());
		download.close();

		awaitSpans("Hash upload", "Process upload", "Resize image");
	}

	/**
	 * Test that work of the local client, which runs in a new thread, stays in the trace of the caller
	 * @throws Exception
	 */
	@Test
	public void testLocalClientKeepsContext() throws Exception {
		HibNode node = tx(() -> content());
		// prepares the schema and uploads a first image
		NodeResponse response = uploadImage(node, "en", "image");
		MeshAuthUser user = db().tx(tx -> {
			return tx.userDao().findMeshAuthUserByUsername(user().getUsername());
		});
		meshDagger().meshLocalClientImpl().setUser(user);
		byte[] image = IOUtils.toByteArray(getClass().getResourceAsStream("/pictures/blume.jpg"));
		otel.clearSpans();

		Span caller = otel.getOpenTelemetry().getTracer("test").spanBuilder("caller").startSpan();
		try (Scope scope = caller.makeCurrent()) {
			call(() -> meshDagger().meshLocalClientImpl().updateNodeBinaryField(PROJECT_NAME, response.getUuid(), "en", response.getVersion(),
				"image", image, "blume2.jpg", "image/jpeg"));
		} finally {
			caller.end();
		}

		awaitSpans("Hash upload");
		assertThat(spans("Hash upload")).as("Hash upload spans")
			.allSatisfy(span -> assertThat(span.getTraceId()).isEqualTo(caller.getSpanContext().getTraceId()));
	}

	/**
	 * Wait until spans with all given names were exported
	 * @param names span names
	 * @throws Exception
	 */
	private void awaitSpans(String... names) throws Exception {
		long end = System.currentTimeMillis() + 10_000;
		Set<String> expected = Set.of(names);
		while (System.currentTimeMillis() < end) {
			Set<String> exported = otel.getSpans().stream().map(SpanData::getName).collect(Collectors.toSet());
			if (exported.containsAll(expected)) {
				return;
			}
			Thread.sleep(20);
		}
		assertThat(otel.getSpans().stream().map(SpanData::getName).collect(Collectors.toSet())).as("Names of the exported spans")
			.containsAll(expected);
	}

	private List<SpanData> spans(String name) {
		return otel.getSpans().stream().filter(span -> name.equals(span.getName())).collect(Collectors.toList());
	}
}
