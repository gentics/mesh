package com.gentics.mesh.otel;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;

import org.junit.Test;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;

/**
 * Test cases for the sampler created by the {@link MeshSamplerProvider}
 */
public class MeshSamplerTest {
	private final static String TRACE_ID = "71ed2eac5bb03cd01bcc828ca0673c1b";

	private final static String SPAN_ID = "a1b2c3d4e5f60718";

	/**
	 * Key and value of the entry in the trace state, which marks requests excluded by the caller (the format of Portal | Java)
	 */
	private final static String EXCLUDED_KEY = "gentics";

	private final static String EXCLUDED_VALUE = "excluded";

	private final static String NODE_PATH = "/api/v2/demo/nodes/5ed4c5ee4b1d4a2c94c5ee4b1d1a2c3b";

	private final Sampler sampler = new MeshSamplerProvider().createSampler(null);

	@Test
	public void testName() {
		assertThat(new MeshSamplerProvider().getName()).as("Sampler name").isEqualTo("gentics_mesh");
	}

	@Test
	public void testProjectRequest() {
		assertThat(sample(Context.root(), SpanKind.SERVER, NODE_PATH, null)).as("Decision").isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
	}

	@Test
	public void testV1Request() {
		assertThat(sample(Context.root(), SpanKind.SERVER, "/api/v1/users", null)).as("Decision").isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
	}

	/**
	 * Test that endpoints of the main port, whose paths end like the excluded paths of the monitoring server, are sampled
	 */
	@Test
	public void testSimilarPaths() {
		for (String path : new String[] { "/api/v2/admin/status", "/api/v2/admin/cluster/status", "/api/v2/search/status", "/api/v1/admin/status" }) {
			assertThat(sample(Context.root(), SpanKind.SERVER, path, null)).as("Decision for " + path).isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
		}
	}

	@Test
	public void testHealthEndpoints() {
		for (String version : new String[] { "v1", "v2" }) {
			for (String endpoint : new String[] { "live", "ready", "writable" }) {
				String path = "/api/" + version + "/health/" + endpoint;
				assertThat(sample(Context.root(), SpanKind.SERVER, path, null)).as("Decision for " + path).isEqualTo(SamplingDecision.DROP);
			}
		}
	}

	@Test
	public void testEventbus() {
		for (String version : new String[] { "v1", "v2" }) {
			for (String suffix : new String[] { "", "/", "/info", "/websocket", "/123/a1b2c3d4/xhr_streaming" }) {
				String path = "/api/" + version + "/eventbus" + suffix;
				assertThat(sample(Context.root(), SpanKind.SERVER, path, null)).as("Decision for " + path).isEqualTo(SamplingDecision.DROP);
			}
		}
	}

	@Test
	public void testMonitoringEndpoints() {
		for (String version : new String[] { "v1", "v2" }) {
			for (String endpoint : new String[] { "metrics", "status", "versions", "cluster/status" }) {
				String path = "/api/" + version + "/" + endpoint;
				assertThat(sample(Context.root(), SpanKind.SERVER, path, null)).as("Decision for " + path).isEqualTo(SamplingDecision.DROP);
			}
		}
	}

	@Test
	public void testRequestWithoutPath() {
		assertThat(sampler.shouldSample(Context.root(), TRACE_ID, "GET", SpanKind.SERVER, Attributes.empty(), Collections.emptyList())
				.getDecision()).as("Decision").isEqualTo(SamplingDecision.DROP);
	}

	@Test
	public void testBackgroundWork() {
		assertThat(sample(Context.root(), SpanKind.INTERNAL, null, true)).as("Decision").isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
	}

	@Test
	public void testNotBackgroundWork() {
		assertThat(sample(Context.root(), SpanKind.INTERNAL, null, false)).as("Decision").isEqualTo(SamplingDecision.DROP);
	}

	@Test
	public void testRootInternalSpan() {
		assertThat(sample(Context.root(), SpanKind.INTERNAL, null, null)).as("Decision").isEqualTo(SamplingDecision.DROP);
	}

	@Test
	public void testRootClientSpan() {
		assertThat(sample(Context.root(), SpanKind.CLIENT, null, null)).as("Decision").isEqualTo(SamplingDecision.DROP);
	}

	/**
	 * Test that the background marker is only respected for internal spans
	 */
	@Test
	public void testRootClientSpanWithBackgroundMarker() {
		assertThat(sample(Context.root(), SpanKind.CLIENT, null, true)).as("Decision").isEqualTo(SamplingDecision.DROP);
	}

	@Test
	public void testChildOfSampledParent() {
		assertThat(sample(parent(false, TraceFlags.getSampled()), SpanKind.CLIENT, null, null)).as("Decision")
				.isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
	}

	@Test
	public void testChildOfNotSampledParent() {
		assertThat(sample(parent(false, TraceFlags.getDefault()), SpanKind.CLIENT, null, null)).as("Decision").isEqualTo(SamplingDecision.DROP);
	}

	@Test
	public void testBackgroundWorkWithNotSampledParent() {
		assertThat(sample(parent(false, TraceFlags.getDefault()), SpanKind.INTERNAL, null, true)).as("Decision").isEqualTo(SamplingDecision.DROP);
	}

	@Test
	public void testRequestWithSampledRemoteParent() {
		assertThat(sample(parent(true, TraceFlags.getSampled()), SpanKind.SERVER, NODE_PATH, null)).as("Decision")
				.isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
	}

	@Test
	public void testHealthEndpointWithSampledRemoteParent() {
		assertThat(sample(parent(true, TraceFlags.getSampled()), SpanKind.SERVER, "/api/v2/health/ready", null)).as("Decision")
				.isEqualTo(SamplingDecision.DROP);
	}

	@Test
	public void testRequestWithNotSampledRemoteParent() {
		assertThat(sample(parent(true, TraceFlags.getDefault()), SpanKind.SERVER, NODE_PATH, null)).as("Decision")
				.isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
	}

	@Test
	public void testEventbusWithNotSampledRemoteParent() {
		assertThat(sample(parent(true, TraceFlags.getDefault()), SpanKind.SERVER, "/api/v2/eventbus/websocket", null)).as("Decision")
				.isEqualTo(SamplingDecision.DROP);
	}

	/**
	 * Test that a request of a caller, which excluded its own request from tracing (marked in the trace state), is not traced
	 */
	@Test
	public void testRequestWithNotSampledRemoteParentExcluded() {
		assertThat(sample(parent(true, TraceFlags.getDefault(), excluded()), SpanKind.SERVER, NODE_PATH, null)).as("Decision")
				.isEqualTo(SamplingDecision.DROP);
	}

	/**
	 * Test that the marker is found among other entries of the trace state
	 */
	@Test
	public void testRequestWithNotSampledRemoteParentExcludedAmongOtherEntries() {
		TraceState traceState = TraceState.builder().put("other", "1").put(EXCLUDED_KEY, EXCLUDED_VALUE).put("caller", "2").build();
		assertThat(sample(parent(true, TraceFlags.getDefault(), traceState), SpanKind.SERVER, NODE_PATH, null)).as("Decision")
				.isEqualTo(SamplingDecision.DROP);
	}

	/**
	 * Test that another value of the key does not exclude the request
	 */
	@Test
	public void testRequestWithNotSampledRemoteParentOtherValue() {
		TraceState traceState = TraceState.builder().put(EXCLUDED_KEY, "other").build();
		assertThat(sample(parent(true, TraceFlags.getDefault(), traceState), SpanKind.SERVER, NODE_PATH, null)).as("Decision")
				.isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
	}

	@Test
	public void testHealthEndpointWithNotSampledRemoteParent() {
		assertThat(sample(parent(true, TraceFlags.getDefault()), SpanKind.SERVER, "/api/v2/health/ready", null)).as("Decision")
				.isEqualTo(SamplingDecision.DROP);
	}

	/**
	 * Test that the marker does not change the decision for a sampled remote parent
	 */
	@Test
	public void testRequestWithSampledRemoteParentExcluded() {
		assertThat(sample(parent(true, TraceFlags.getSampled(), excluded()), SpanKind.SERVER, NODE_PATH, null)).as("Decision")
				.isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
	}

	/**
	 * Let the sampler decide
	 * @param parentContext parent context
	 * @param kind span kind
	 * @param path url.path attribute, may be null
	 * @param background mesh.background attribute, may be null
	 * @return sampling decision
	 */
	protected SamplingDecision sample(Context parentContext, SpanKind kind, String path, Boolean background) {
		AttributesBuilder attributes = Attributes.builder();
		if (path != null) {
			attributes.put(MeshSampler.URL_PATH, path);
		}
		if (background != null) {
			attributes.put(MeshSampler.BACKGROUND, background);
		}
		return sampler.shouldSample(parentContext, TRACE_ID, "span", kind, attributes.build(), Collections.emptyList()).getDecision();
	}

	/**
	 * Create a context with a parent span
	 * @param remote true for a remote parent
	 * @param flags trace flags of the parent
	 * @return context
	 */
	protected Context parent(boolean remote, TraceFlags flags) {
		return parent(remote, flags, TraceState.getDefault());
	}

	/**
	 * Create a context with a parent span
	 * @param remote true for a remote parent
	 * @param flags trace flags of the parent
	 * @param traceState trace state of the parent
	 * @return context
	 */
	protected Context parent(boolean remote, TraceFlags flags, TraceState traceState) {
		SpanContext spanContext = remote ? SpanContext.createFromRemoteParent(TRACE_ID, SPAN_ID, flags, traceState)
				: SpanContext.create(TRACE_ID, SPAN_ID, flags, traceState);
		return Context.root().with(Span.wrap(spanContext));
	}

	/**
	 * Create a trace state, which marks the caller's request as excluded from tracing
	 * @return trace state
	 */
	protected TraceState excluded() {
		return TraceState.builder().put(EXCLUDED_KEY, EXCLUDED_VALUE).build();
	}
}
