package com.gentics.mesh.otel;

import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties;
import io.opentelemetry.sdk.autoconfigure.spi.traces.ConfigurableSamplerProvider;
import io.opentelemetry.sdk.trace.samplers.Sampler;

/**
 * Provider for the sampler "gentics_mesh" (selected with OTEL_TRACES_SAMPLER=gentics_mesh).
 * Spans without parent and spans with a remote parent are sampled by the {@link MeshSampler}, all other spans follow the
 * sampling decision of their parent. The remote parent's sampling decision is ignored, so that requests of callers which
 * do not trace their own work (e.g. background work of the CMS) are traced under the caller's trace ID. Except requests, whose caller
 * marked its own request as excluded from tracing in the trace state (see {@link MeshSampler#EXCLUDED_TRACE_STATE_KEY}).
 */
public class MeshSamplerProvider implements ConfigurableSamplerProvider {
	/**
	 * Name of the sampler
	 */
	public final static String NAME = "gentics_mesh";

	@Override
	public Sampler createSampler(ConfigProperties config) {
		Sampler mesh = new MeshSampler();
		return Sampler.parentBasedBuilder(mesh).setRemoteParentSampled(mesh).setRemoteParentNotSampled(mesh).build();
	}

	@Override
	public String getName() {
		return NAME;
	}
}
