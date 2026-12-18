package com.gentics.mesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.Layout;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;

/**
 * Test the log pattern of the default logging configuration (<code>logback.default.xml</code>): the trace ID is added
 * when the agent puts it into the MDC, otherwise the output is unchanged.
 */
public class LogPatternTest {
	/**
	 * Pattern of the default logging configuration before the trace ID was added
	 */
	private static final String PREVIOUS_PATTERN = "%d{HH:mm:ss.SSS} [%meshName] %-5level [%thread] [%logger{20}] - %msg%n";

	private LoggerContext context;

	private Layout<ILoggingEvent> layout;

	@Before
	@SuppressWarnings("unchecked")
	public void setup() throws Exception {
		context = new LoggerContext();
		JoranConfigurator configurator = new JoranConfigurator();
		configurator.setContext(context);
		configurator.doConfigure(getClass().getResource("/logback.default.xml"));
		ConsoleAppender<ILoggingEvent> appender = (ConsoleAppender<ILoggingEvent>) context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("STDOUT");
		layout = ((LayoutWrappingEncoder<ILoggingEvent>) appender.getEncoder()).getLayout();
	}

	@After
	public void tearDown() {
		context.stop();
	}

	@Test
	public void testWithoutTraceId() {
		PatternLayout previous = new PatternLayout();
		previous.setContext(context);
		previous.setPattern(PREVIOUS_PATTERN);
		previous.start();
		LoggingEvent event = event(Map.of());

		assertThat(layout.doLayout(event)).as("Log line without trace ID").isEqualTo(previous.doLayout(event))
			.endsWith("[c.g.m.t.LogPatternTest] - Added project router {demo}" + System.lineSeparator());
	}

	@Test
	public void testWithTraceId() {
		LoggingEvent event = event(Map.of("trace_id", "4bf92f3577b34da6a3ce929d0e0e4736", "span_id", "00f067aa0ba902b7"));

		assertThat(layout.doLayout(event)).as("Log line with trace ID")
			.endsWith("[c.g.m.t.LogPatternTest] trace_id=4bf92f3577b34da6a3ce929d0e0e4736 - Added project router {demo}" + System.lineSeparator());
	}

	@Test
	public void testWithTraceIdOfSampledSpan() {
		LoggingEvent event = event(Map.of("trace_id", "4bf92f3577b34da6a3ce929d0e0e4736", "span_id", "00f067aa0ba902b7", "trace_flags", "03"));

		assertThat(layout.doLayout(event)).as("Log line with the trace ID of a sampled span")
			.endsWith("[c.g.m.t.LogPatternTest] trace_id=4bf92f3577b34da6a3ce929d0e0e4736 - Added project router {demo}" + System.lineSeparator());
	}

	@Test
	public void testWithTraceIdOfSpanNotSampled() {
		PatternLayout previous = new PatternLayout();
		previous.setContext(context);
		previous.setPattern(PREVIOUS_PATTERN);
		previous.start();

		// the agent puts the IDs into the MDC also for requests, which the sampler drops
		for (String flags : List.of("00", "02")) {
			LoggingEvent event = event(Map.of("trace_id", "4bf92f3577b34da6a3ce929d0e0e4736", "span_id", "00f067aa0ba902b7", "trace_flags", flags));

			assertThat(layout.doLayout(event)).as("Log line with the trace ID of a span, which is not sampled (trace flags " + flags + ")")
				.isEqualTo(previous.doLayout(event));
		}
	}

	private LoggingEvent event(Map<String, String> mdc) {
		LoggingEvent event = new LoggingEvent(Logger.FQCN, context.getLogger(LogPatternTest.class), Level.INFO, "Added project router {demo}", null,
			null);
		event.setMDCPropertyMap(mdc);
		return event;
	}
}
