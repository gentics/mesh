package com.gentics.mesh.search.verticle;

import com.gentics.mesh.core.rest.MeshEvent;
import com.gentics.mesh.core.rest.event.MeshEventModel;

import io.opentelemetry.api.trace.SpanContext;

/**
 * POJO for passing along the eventbus message + event type.
 */
public class MessageEvent {

	public final MeshEventModel message;
	public final MeshEvent event;

	/**
	 * Span context of the trace, which sent the event (from the trace context headers of the message), invalid if the
	 * message had none
	 */
	public final SpanContext link;

	public MessageEvent(MeshEvent event, MeshEventModel message) {
		this(event, message, SpanContext.getInvalid());
	}

	public MessageEvent(MeshEvent event, MeshEventModel message, SpanContext link) {
		this.event = event;
		this.message = message;
		this.link = link;
	}
}
