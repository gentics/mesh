package com.gentics.mesh.plugin.forms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.slf4j.Logger.ROOT_LOGGER_NAME;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.apache.commons.io.IOUtils;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gentics.mesh.plugin.forms.config.FormsConfig;
import com.gentics.mesh.plugin.forms.dagger.FormsPluginModule;
import com.gentics.mesh.plugin.forms.model.Form;
import com.gentics.mesh.plugin.forms.model.schema.FormData;
import com.gentics.mesh.plugin.forms.model.schema.FormDataProperty;
import com.gentics.mesh.plugin.forms.model.schema.PostedData;
import com.gentics.mesh.plugin.forms.service.FormService;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;

/**
 * Test the masking of {@link com.gentics.mesh.plugin.forms.model.AdminMailElement} values in the round trip
 * FormGen → validate → FormGen → submit (SUP-20562), using the form "admin_mail_element.json".
 */
public class AdminMailMaskingTest {
	private static final String ELEMENT = "adminmail1";

	private static final String LANGUAGE = "en";

	private ObjectMapper objectMapper;

	private Form form;

	@Before
	public void setup() throws IOException, URISyntaxException {
		FormsConfig config = new FormsConfig();
		config.setTemplatesPath(new File(AdminMailMaskingTest.class.getResource("/templates").toURI()).getPath());
		objectMapper = new FormsPluginModule().provideObjectMapper(config);

		form = objectMapper.readValue(
				IOUtils.toString(AdminMailMaskingTest.class.getResource("admin_mail_element.json"), StandardCharsets.UTF_8),
				Form.class);
	}

	/**
	 * The validate response must return the selected admin mail option masked (identifier = display name), and
	 * feeding that response value back in (as FormGen does on submit) must resolve to the selected email address.
	 */
	@Test
	public void testValidateResponseKeepsAdminMailMasked() throws IOException {
		// Request to validate, as sent by FormGen, reverse-mapped like FormDataCreateContext.getPostedData() does
		PostedData validateRequest = FormService.adminMailLabelToValue(form,
				posted(Map.of("identifier", "Admin 1", "displayName", "Admin 1")), LANGUAGE);

		FormData validateResponse = FormService.buildDefaultFormData(validateRequest, form, "form-uuid",
				Collections.emptyMap(), LANGUAGE, Collections.emptyMap());

		String responseJson = objectMapper.writeValueAsString(validateResponse);
		assertThat(responseJson).as("Validate response").doesNotContain("admin1@green.mail");

		// FormGen submits the value it got from the validate response
		Object returnedValue = objectMapper.readValue(responseJson, FormData.class).getProperties().get(ELEMENT).getValue();
		PostedData submitRequest = FormService.adminMailLabelToValue(form, posted(returnedValue), LANGUAGE);

		assertThat(submitRequest.getAllStrings(ELEMENT)).as("Submitted admin mail").containsExactly("admin1@green.mail");
	}

	/**
	 * A submitted admin mail value that matches no option label is dropped, and a warning is logged.
	 */
	@Test
	public void testUnknownAdminMailValueIsLogged() {
		LoggerContext lc = (LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
		ch.qos.logback.classic.Logger logger = lc.getLogger(ROOT_LOGGER_NAME);

		@SuppressWarnings("unchecked")
		Appender<ILoggingEvent> appender = mock(Appender.class);
		try {
			logger.addAppender(appender);

			PostedData result = FormService.adminMailLabelToValue(form, posted("Unknown"), LANGUAGE);
			assertThat(result.getAllStrings(ELEMENT)).as("Submitted admin mail").isEmpty();

			ArgumentCaptor<ILoggingEvent> argument = ArgumentCaptor.forClass(ILoggingEvent.class);
			verify(appender, atLeastOnce()).doAppend(argument.capture());
			List<String> warnings = argument.getAllValues().stream()
					.filter(event -> Objects.equals(event.getLevel(), Level.WARN))
					.map(ILoggingEvent::getFormattedMessage)
					.collect(Collectors.toList());
			assertThat(warnings).as("Logged warnings").containsExactly(
					"Dropping submitted value {Unknown} of admin mail element {adminmail1} in form {Selection fields}, because it does not match the label of any option in language {en}");
		} finally {
			logger.detachAppender(appender);
		}
	}

	/**
	 * Create posted data containing the given value for the admin mail element
	 * @param value value
	 * @return posted data
	 */
	private PostedData posted(Object value) {
		FormDataProperty property = new FormDataProperty();
		property.setValue(value);
		return new PostedData(form, Map.of(ELEMENT, property));
	}
}
