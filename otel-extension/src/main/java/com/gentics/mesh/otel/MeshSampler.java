package com.gentics.mesh.otel;

import java.util.List;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;

/**
 * Sampler, which samples the server spans of incoming requests to Mesh and the internal spans of background work,
 * which are marked with the attribute {@link #BACKGROUND}.
 * Requests to the health endpoints, the event bus bridge and the monitoring server are not sampled,
 * neither are all other spans without a parent (e.g. database access of timers and during the startup).
 * Requests with a remote parent, which is not sampled and whose trace state marks the caller's request as excluded from tracing
 * ({@link #EXCLUDED_TRACE_STATE_KEY}={@link #EXCLUDED_TRACE_STATE_VALUE}, set by Portal | Java), are not sampled either.
 * Used as root sampler of a parent based sampler (see {@link MeshSamplerProvider}), so that
 * the work done for a sampled request or background job is sampled as well.
 */
public class MeshSampler implements Sampler {
	/**
	 * Attribute containing the path of the requested URL
	 */
	public final static AttributeKey<String> URL_PATH = AttributeKey.stringKey("url.path");

	/**
	 * Attribute marking the root span of background work (e.g. a job), which is sampled
	 */
	public final static AttributeKey<Boolean> BACKGROUND = AttributeKey.booleanKey("mesh.background");

	/**
	 * Path prefixes of requests, which are not sampled (the health endpoints and the event bus bridge, whose websocket span never ends)
	 */
	public final static List<String> EXCLUDED_PREFIXES = List.of("/api/v1/health/", "/api/v2/health/", "/api/v1/eventbus", "/api/v2/eventbus");

	/**
	 * Paths of requests, which are not sampled (the endpoints of the monitoring server, which do not exist on the main port)
	 */
	public final static List<String> EXCLUDED_PATHS = List.of("/api/v1/metrics", "/api/v2/metrics", "/api/v1/status", "/api/v2/status",
			"/api/v1/versions", "/api/v2/versions", "/api/v1/cluster/status", "/api/v2/cluster/status");

	/**
	 * Key of the trace state entry, with which callers mark their requests as excluded from tracing
	 */
	public final static String EXCLUDED_TRACE_STATE_KEY = "gentics";

	/**
	 * Value of the trace state entry, with which callers mark their requests as excluded from tracing
	 */
	public final static String EXCLUDED_TRACE_STATE_VALUE = "excluded";

	@Override
	public SamplingResult shouldSample(Context parentContext, String traceId, String name, SpanKind spanKind,
			Attributes attributes, List<LinkData> parentLinks) {
		if (isExcludedByCaller(Span.fromContext(parentContext).getSpanContext())) {
			return SamplingResult.drop();
		}
		if ((spanKind == SpanKind.SERVER && isSampledPath(attributes.get(URL_PATH)))
				|| (spanKind == SpanKind.INTERNAL && Boolean.TRUE.equals(attributes.get(BACKGROUND)))) {
			return SamplingResult.recordAndSample();
		} else {
			return SamplingResult.drop();
		}
	}

	@Override
	public String getDescription() {
		return "MeshSampler";
	}

	/**
	 * Check whether the given parent is a remote parent, which is not sampled and marks the caller's request as excluded from tracing
	 * @param parent parent span context
	 * @return true for parents of excluded requests
	 */
	protected boolean isExcludedByCaller(SpanContext parent) {
		return parent.isRemote() && !parent.isSampled() && EXCLUDED_TRACE_STATE_VALUE.equals(parent.getTraceState().get(EXCLUDED_TRACE_STATE_KEY));
	}

	/**
	 * Check whether requests to the given path are sampled
	 * @param path path, may be null
	 * @return true for sampled paths
	 */
	protected boolean isSampledPath(String path) {
		if (path == null || EXCLUDED_PATHS.contains(path)) {
			return false;
		}
		return EXCLUDED_PREFIXES.stream().noneMatch(path::startsWith);
	}
}
