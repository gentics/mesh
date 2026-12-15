package com.gentics.mesh.plugin.forms;

import static com.gentics.mesh.test.ClientHelper.call;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.slf4j.Logger.ROOT_LOGGER_NAME;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.mail.Address;
import javax.mail.BodyPart;
import javax.mail.Message;
import javax.mail.MessagingException;
import javax.mail.internet.MimeMessage;
import javax.mail.internet.MimeMultipart;

import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.After;
import org.junit.Before;
import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameter;
import org.junit.runners.Parameterized.Parameters;
import org.mockito.ArgumentCaptor;

import com.gentics.mesh.core.rest.error.GenericRestException;
import com.gentics.mesh.core.rest.node.NodeResponse;
import com.gentics.mesh.core.rest.node.field.list.NodeFieldList;
import com.gentics.mesh.json.JsonUtil;
import com.gentics.mesh.plugin.forms.model.response.FormOnlineResponse;
import com.gentics.mesh.plugin.forms.model.schema.FormData;
import com.gentics.mesh.plugin.forms.model.schema.FormDataProperty;
import com.gentics.mesh.plugin.forms.service.FormDataService;
import com.gentics.mesh.plugin.forms.test.ResponseWithCookies;
import com.gentics.mesh.plugin.forms.util.RxUtil;
import com.gentics.mesh.rest.client.MeshBinaryResponse;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import okhttp3.Cookie;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Test cases for posting data to a form for multiple languages.
 */
@RunWith(value = Parameterized.class)
public class FormPostDataTest extends AbstractFormPostDataTest {

	// Set to a higher value for debugging (value is in ms).
	private static final int MAIL_TIMEOUT = 5_000;

	@Parameters(name = "{index}: language {0}")
	public static Collection<Object[]> data() {
		Collection<Object[]> data = new ArrayList<>();
		for (String language : Arrays.asList("en", "it")) {
			data.add(new Object[] { language });
		}
		return data;
	}

	@Parameter(0)
	public String language;

	/**
	 * Name of the file containing the definition of the form with a single input field (in the tested language)
	 */
	protected String inputFieldForm;

	/**
	 * Name of the file containing the definition of a form with an inactive element (in the tested language)
	 */
	protected String inactiveForm;


	@Before
	public void setup() {
		super.setup();

		inputFieldForm = "inputfield_languages_" + language + ".json";
		inactiveForm = "inactive_" + language + ".json";
	}

	@After
	public void tearDown() throws IOException {
		super.tearDown();
	}

	/**
	 * Test posting data to a form
	 *
	 * @throws IOException
	 */
	@Test
	public void testPostMultilineData() throws IOException {
		runCaseForValue("\nsome\nValue\n");
	}

	/**
	 * Test posting data to a form
	 *
	 * @throws IOException
	 */
	@Test
	public void testPostData() throws IOException {
		runCaseForValue("someValue");
	}

	@Test
	public void testCancelNoData() throws IOException {
		String uuid = createForm(inputFieldForm);

		Request postRequest = new Request.Builder()
				.url(projectUrl(String.format("/form/%s/cancel", uuid))).header("Referer", "ref")
				.post(RequestBody.EMPTY).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful())
				.as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.code()).as("Response code").isEqualTo(200);
	}

	/**
	 * Test trying cancelling an already published form data
	 *
	 * @throws IOException
	 */
	@Test
	public void testCancelPublishedData() throws IOException {
		Pair<String, String> formDataPair = runCaseForValue("someValue");

		RequestBody requestBody = new MultipartBody.Builder().setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest
						.makeFormdataMultipart(formDataPair.getKey(), formDataPair.getValue(), Map.of()))
				.build();
		okio.Buffer buffer = new okio.Buffer();
		requestBody.writeTo(buffer);
		System.out.println(buffer.readUtf8());

		Request postRequest = new Request.Builder()
				.url(projectUrl(String.format("/form/%s/cancel?formDataUuid=%s", formDataPair.getKey(), formDataPair.getValue()))).header("Referer", "ref")
				.post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful())
				.as(String.format("Response success %d (%s)", response.code(), response.message())).isFalse();
		assertThat(response.code()).as("Response code").isEqualTo(404);
		assertThat(getFormDataNodes(formDataPair.getKey())).as("Form data").isNotEmpty();
	}

	/**
	 * Test trying cancelling an already published form data
	 *
	 * @throws IOException
	 */
	@Test
	public void testCancelDraftData() throws IOException {
		Pair<String, String> formDataPair = runCaseForValue("someValue", false);

		RequestBody requestBody = new MultipartBody.Builder().setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest
						.makeFormdataMultipart(formDataPair.getKey(), formDataPair.getValue(), Map.of()))
				.build();
		okio.Buffer buffer = new okio.Buffer();
		requestBody.writeTo(buffer);
		System.out.println(buffer.readUtf8());

		Request postRequest = new Request.Builder()
				.url(projectUrl(String.format("/form/%s/cancel?formDataUuid=%s", formDataPair.getKey(), formDataPair.getValue()))).header("Referer", "ref")
				.post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful())
				.as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.code()).as("Response code").isGreaterThanOrEqualTo(200).isLessThan(300);
		assertThat(getFormDataNodes(formDataPair.getKey(), language)).as("Form data").isEmpty();
	}

	@Test
	public void testValidateDataWithDefaultValue() throws IOException {
		String uuid = createForm("inputfield_number_validation.json");

		RequestBody requestBody = new MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("formdata",
				AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("number", "100500")))
				.build();
		okio.Buffer buffer = new okio.Buffer();
		requestBody.writeTo(buffer);
		System.out.println(buffer.readUtf8());

		Request postRequest = new Request.Builder()
				.url(projectUrl(String.format("/form/%s/validate?lang=%s", uuid, language))).header("Referer", "ref")
				.post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful())
				.as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.code()).as("Response code").isGreaterThanOrEqualTo(200).isLessThan(300);
		JsonObject body = new JsonObject(response.body().string());
		assertThat(body.getBoolean("hasValidationErrors")).isEqualTo(true);
		assertThat(body.getJsonObject("properties").getJsonObject("number").getString("value")).isEqualTo("100500");
		String expectedMessage = Strings.CI.equals(language, "en") ? "The value 100500 is too large." : "Il valore 100500 è troppo grande.";
		assertThat(body.getJsonObject("properties").getJsonObject("number").getString("validationMessage")).isEqualTo(expectedMessage);
	}

	private Pair<String, String> runCaseForValue(String value) throws GenericRestException, IOException {
		return runCaseForValue(value, true);
	}

	private Pair<String, String> runCaseForValue(String value, boolean publish) throws GenericRestException, IOException {
		String uuid = createForm(inputFieldForm);

		RequestBody requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", value)))
			.build();
		okio.Buffer buffer = new okio.Buffer();
		requestBody.writeTo(buffer);
		System.out.println(buffer.readUtf8());

		Request postRequest = new Request.Builder()
			.url(projectUrl(String.format("/form/%s/%s?lang=%s", uuid, (publish ? "submit" : "save"), language)))
			.header("Referer", "ref")
			.post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.code()).as("Response code").isGreaterThanOrEqualTo(200).isLessThan(300);
		if (publish) {
		Optional<Cookie> cookie = Cookie.parseAll(postRequest.url(), response.headers()).stream()
			.filter(c -> FormDataService.COOKIE_NAME_DATA.equals(c.name()))
			.findFirst();

		assertThat(cookie).as("Cookie").isPresent();
		assertThat(cookie.get()).as("Cookie").matches(c -> "".equals(c.value()), "Value is empty").matches(
			c -> c.expiresAt() < System.currentTimeMillis(),
			"is expired");
		}

		return Pair.of(uuid, assertSingleDataNode(uuid, dataNode -> {
			assertThat(dataNode.getFields().getStringField("input1").getString()).as("Data Node Field").isEqualTo(value);
			assertThat(dataNode.getVersion()).as("Data Node Version").isEqualTo(publish ? "1.0" : "0.1");
		}).getUuid());
	}

	/**
	 * Test posting incomplete data to a form
	 * @throws IOException
	 */
	@Test
	public void testPostDataIncomplete() throws IOException {
		String uuid = createForm(inputFieldForm);

		RequestBody requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", "")))
				.build();

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang="+language)).header("Referer", "ref").post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		Optional<Cookie> cookie = Cookie.parseAll(postRequest.url(), response.headers()).stream().filter(c -> FormDataService.COOKIE_NAME_DATA.equals(c.name()))
				.findFirst();

		NodeResponse dataNode = assertSingleDataNode(uuid, node -> {
			assertThat(node.getFields().getStringField("input1").getString()).as("Data Node Field").isEqualTo("");
			assertThat(node.getVersion()).as("Data Node Version").isEqualTo("0.1");
		});

		requestBody = RequestBody.create(
				new JsonObject().put("formID", uuid).put("formDataUuid", dataNode.getUuid()).encode(), 
				MediaType.parse("application/json; charset=utf-8"));

		Request getRequest = new Request.Builder()
				.headers(auth(true))
				.url(projectUrl("/form/" + uuid + "/load?lang=" + language))
				.post(requestBody).build();

		response = client().newCall(getRequest).execute();

		assertThat(response.code())
			.as("Response code")
			.isEqualTo(HttpResponseStatus.OK.code());

		assertThat(cookie).as("Cookie").isPresent();
		assertThat(cookie.get()).as("Cookie").matches(c -> dataNode.getUuid().equals(c.value()), "Value is not empty");
	}

	/**
	 * Test posting the form where several single- and multi-upload elements mix
	 */
	@Test
	public void testPostDataMessedUp() throws IOException {
		String formDefinition = "messed_up_but_valid.json";
		String formUuid = createForm(formDefinition);

		Map<String, Object> formDataMap = Map.of(
				"input1", "test",
				"file1", getFileData(formDefinition),
				"file2", getFileData(formDefinition),
				"filesssss", Arrays.asList(getFileData("multipage.json"), getFileData("multipage.json")),
				"sssss", Arrays.asList(getFileData("multipage.html")));

		// Make update post containing all fields including two files.
		MultipartBody requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(formUuid, null, formDataMap))
			.addFormDataPart(fileUploadKey("file1"), formDefinition, requestBodyFromFile(formDefinition))
			.addFormDataPart(fileUploadKey("file2"), formDefinition, requestBodyFromFile(formDefinition))
			.addFormDataPart(fileUploadKey("filesssss", 0), "multipage.0.json", requestBodyFromFile("multipage.json"))
			.addFormDataPart(fileUploadKey("filesssss", 1), "multipage.1.json", requestBodyFromFile("multipage.json"))
			.addFormDataPart(fileUploadKey("sssss", 0), "multipage.html", requestBodyFromFile("multipage.html"))
			.build();

		Request request = new Request.Builder()
			.url(projectUrl("/form/" + formUuid + "/submit?lang=" + language))
			.post(requestBody)
			.build();
		Response response = client().newCall(request).execute();

		// Result must be successful and there must still be exactly one data node.
		assertThat(response.isSuccessful())
			.as(String.format("Response success %d (%s)", response.code(), response.message()))
			.isTrue();

		NodeResponse dataNode = assertSingleDataNode(formUuid, node -> {/* Nothing more to assert */});

		String lang = dataNode.getLanguage();

		// Assert that the correct files have been uploaded.
		for (int i = 1; i <= 2; i++) {
			String fieldName = String.format("file%d", i);
			String itemUuid = dataNode.getFields().getNodeField(fieldName).getUuid();
			MeshBinaryResponse file = call(() -> server.client().downloadBinaryField(PROJECT_NAME, itemUuid, lang, "binary"));

			assertThat(file.getFilename())
				.as(String.format("Filename %d", i))
				.isEqualTo(formDefinition);

			Buffer buffer = RxUtil.readEntireData(file.getFlowable()).blockingGet();

			assertThat(buffer.toString())
				.as(String.format("File contents", i))
				.isEqualTo(fromFile(formDefinition));
		}
		MeshBinaryResponse download;
		Buffer buffer;
		for (int i = 0; i < 2; i++) {
			// Fetch through Mesh
			String itemUuid = dataNode.getFields().getNodeFieldList("filesssss").getItems().get(i).getUuid();
			download = call(() -> server.client().downloadBinaryField(PROJECT_NAME, itemUuid, dataNode.getLanguage(), "binary"));
			assertThat(download.getFilename()).as("Filename").isEqualTo("multipage." + i + ".json");

			buffer = RxUtil.readEntireData(download.getFlowable()).blockingGet();
			assertThat(buffer.toString()).as("File contents").isEqualTo(fromFile("multipage.json"));

			// Fetch through Forms Plugin
			request = new Request.Builder()
					.url(projectUrl("/forms/" + formUuid + "/data/" + dataNode.getUuid() + "/binary/filesssss/" + i + "?lang=" + language))
					.headers(auth(true))
					.get()
					.build();
			response = client().newCall(request).execute();
			assertThat(response.body().string()).as("File contents").isEqualTo(fromFile("multipage.json"));
		}
		for (int i = 0; i < 1; i++) {
			// Fetch through Mesh
			String itemUuid = dataNode.getFields().getNodeFieldList("sssss").getItems().get(i).getUuid();
			download = call(() -> server.client().downloadBinaryField(PROJECT_NAME, itemUuid, dataNode.getLanguage(), "binary"));
			assertThat(download.getFilename()).as("Filename").isEqualTo("multipage.html");

			buffer = RxUtil.readEntireData(download.getFlowable()).blockingGet();
			assertThat(buffer.toString()).as("File contents").isEqualTo(fromFile("multipage.html"));

			// Fetch through Forms Plugin
			request = new Request.Builder()
					.url(projectUrl("/forms/" + formUuid + "/data/" + dataNode.getUuid() + "/binary/sssss/" + i + "?lang=" + language))
					.headers(auth(true))
					.get()
					.build();
			response = client().newCall(request).execute();
			assertThat(response.body().string()).as("File contents").isEqualTo(fromFile("multipage.html"));
		}
		
	}

	/**
	 * Test requesting data of a form where several single- and multi-upload elements mix
	 */
	@Test
	public void testReportMessedUpFileForm() throws IOException {
		String formDefinition = "messed_up_but_valid.json";
		String formUuid = createForm(formDefinition);

		Map<String, Object> formDataMap = Map.of(
				"input1", "test",
				"file1", getFileData(formDefinition),
				"file2", getFileData(formDefinition),
				"filesssss", Arrays.asList(getFileData("multipage.json"), getFileData("multipage.json")),
				"sssss", Arrays.asList(getFileData("multipage.html")));

		// Make update post containing all fields including two files.
		MultipartBody requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(formUuid, null, formDataMap))
			.addFormDataPart(fileUploadKey("file1"), formDefinition, requestBodyFromFile(formDefinition))
			.addFormDataPart(fileUploadKey("file2"), formDefinition, requestBodyFromFile(formDefinition))
			.addFormDataPart(fileUploadKey("filesssss", 0), "multipage.0.json", requestBodyFromFile("multipage.json"))
			.addFormDataPart(fileUploadKey("filesssss", 1), "multipage.1.json", requestBodyFromFile("multipage.json"))
			.addFormDataPart(fileUploadKey("sssss", 0), "multipage.html", requestBodyFromFile("multipage.html"))
			.build();

		Request request = new Request.Builder()
			.url(projectUrl("/form/" + formUuid + "/save?lang=" + language))
			.post(requestBody)
			.build();
		Response response = client().newCall(request).execute();

		// Result must be successful and there must still be exactly one data node.
		assertThat(response.isSuccessful())
			.as(String.format("Response success %d (%s)", response.code(), response.message()))
			.isTrue();

		NodeResponse dataNode = assertSingleDataNode(formUuid, node -> {/* Nothing more to assert */});

		request = new Request.Builder()
			.url(projectUrl("/forms/" + formUuid + "/data?q=e&publishedOnly=false"))
			.headers(auth(true))
			.get()
			.build();
		response = client().newCall(request).execute();

		// Result must be successful and there must still be exactly one data node.
		assertThat(response.isSuccessful())
			.as(String.format("Response success %d (%s)", response.code(), response.message()))
			.isTrue();

		JsonObject data = new JsonObject(response.body().string());
		assertThat(data.getJsonArray("entries")).as("Entries").isNotNull().hasSize(1);
		assertThat(data.getJsonArray("entries").getJsonObject(0).getString("uuid")).isEqualTo(dataNode.getUuid());
	}

	/**
	 * Test requesting data of a form with a query, which only matches the filenames of uploaded files
	 */
	@Test
	public void testReportFilterByFileName() throws IOException {
		String formDefinition = "messed_up_but_valid.json";
		String formUuid = createForm(formDefinition);

		Map<String, Object> formDataMap = Map.of(
				"input1", "test",
				"file1", getFileData(formDefinition),
				"file2", getFileData(formDefinition),
				"filesssss", Arrays.asList(getFileData("multipage.json"), getFileData("multipage.json")),
				"sssss", Arrays.asList(getFileData("multipage.html")));

		MultipartBody requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(formUuid, null, formDataMap))
			.addFormDataPart(fileUploadKey("file1"), formDefinition, requestBodyFromFile(formDefinition))
			.addFormDataPart(fileUploadKey("file2"), formDefinition, requestBodyFromFile(formDefinition))
			.addFormDataPart(fileUploadKey("filesssss", 0), "multipage.0.json", requestBodyFromFile("multipage.json"))
			.addFormDataPart(fileUploadKey("filesssss", 1), "multipage.1.json", requestBodyFromFile("multipage.json"))
			.addFormDataPart(fileUploadKey("sssss", 0), "multipage.html", requestBodyFromFile("multipage.html"))
			.build();

		Request request = new Request.Builder()
			.url(projectUrl("/form/" + formUuid + "/save?lang=" + language))
			.post(requestBody)
			.build();
		Response response = client().newCall(request).execute();
		assertThat(response.isSuccessful())
			.as(String.format("Response success %d (%s)", response.code(), response.message()))
			.isTrue();

		NodeResponse dataNode = assertSingleDataNode(formUuid, node -> {/* Nothing more to assert */});

		// filename of the single upload elements
		assertThat(findDataUuids(formUuid, "messed_up")).as("Data found by single upload filename").containsExactly(dataNode.getUuid());
		// filename of the second file of a multi upload element
		assertThat(findDataUuids(formUuid, "multipage.1")).as("Data found by multi upload filename").containsExactly(dataNode.getUuid());
		// filename of the other multi upload element
		assertThat(findDataUuids(formUuid, "multipage.html")).as("Data found by multi upload filename").containsExactly(dataNode.getUuid());
		// neither a value nor a filename
		assertThat(findDataUuids(formUuid, "nomatch")).as("Data found by non-matching query").isEmpty();
	}

	/**
	 * Find the data of the given form with the given query
	 * @param formUuid form UUID
	 * @param query query
	 * @return list of UUIDs of the found data
	 * @throws IOException
	 */
	protected List<String> findDataUuids(String formUuid, String query) throws IOException {
		Request request = new Request.Builder()
			.url(projectUrl("/forms/" + formUuid + "/data?q=" + query + "&publishedOnly=false"))
			.headers(auth(true))
			.get()
			.build();
		Response response = client().newCall(request).execute();
		String body = response.body().string();
		assertThat(response.isSuccessful())
			.as(String.format("Response success %d (%s): %s", response.code(), response.message(), body))
			.isTrue();

		JsonObject data = new JsonObject(body);
		assertThat(data.getJsonArray("entries")).as("Entries").isNotNull();
		return data.getJsonArray("entries").stream().map(JsonObject.class::cast).map(entry -> entry.getString("uuid")).toList();
	}


	/**
	 * Test canceling form where several single- and multi-upload elements mix
	 */
	@Test
	public void testCancelMessedUpFileForm() throws IOException {
		String formDefinition = "messed_up_but_valid.json";
		String formUuid = createForm(formDefinition);

		Map<String, Object> formDataMap = Map.of(
				"input1", "test",
				"file1", getFileData(formDefinition),
				"file2", getFileData(formDefinition),
				"filesssss", Arrays.asList(getFileData("multipage.json"), getFileData("multipage.json")),
				"sssss", Arrays.asList(getFileData("multipage.html")));

		// Make update post containing all fields including two files.
		MultipartBody requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(formUuid, null, formDataMap))
			.addFormDataPart(fileUploadKey("file1"), formDefinition, requestBodyFromFile(formDefinition))
			.addFormDataPart(fileUploadKey("file2"), formDefinition, requestBodyFromFile(formDefinition))
			.addFormDataPart(fileUploadKey("filesssss", 0), "multipage.0.json", requestBodyFromFile("multipage.json"))
			.addFormDataPart(fileUploadKey("filesssss", 1), "multipage.1.json", requestBodyFromFile("multipage.json"))
			.addFormDataPart(fileUploadKey("sssss", 0), "multipage.html", requestBodyFromFile("multipage.html"))
			.build();

		Request postRequest = new Request.Builder()
			.url(projectUrl("/form/" + formUuid + "/save?lang=" + language))
			.post(requestBody)
			.build();
		Response response = client().newCall(postRequest).execute();

		// Result must be successful and there must still be exactly one data node.
		assertThat(response.isSuccessful())
			.as(String.format("Response success %d (%s)", response.code(), response.message()))
			.isTrue();

		NodeResponse dataNode = assertSingleDataNode(formUuid, node -> {/* Nothing more to assert */});
		NodeFieldList filesssss = dataNode.getFields().getNodeFieldList("filesssss");
		NodeFieldList sssss = dataNode.getFields().getNodeFieldList("sssss");
		assertThat(filesssss).as("Multifile upload `filesssss`").isNotNull();
		assertThat(sssss).as("Multifile upload `filesssss`").isNotNull();

		requestBody = new MultipartBody.Builder().setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest
						.makeFormdataMultipart(formUuid, dataNode.getUuid(), Map.of()))
				.build();
		okio.Buffer buffer = new okio.Buffer();
		requestBody.writeTo(buffer);
		System.out.println(buffer.readUtf8());

		postRequest = new Request.Builder()
				.headers(auth(true))
				.url(projectUrl(String.format("/form/%s/cancel?formDataUuid=%s", formUuid, dataNode.getUuid()))).header("Referer", "ref")
				.post(requestBody).build();
		response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful())
				.as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.code()).as("Response code").isGreaterThanOrEqualTo(200).isLessThan(300);
		assertThat(getFormDataNodes(formUuid, language)).as("Form data").isEmpty();

		for (int i = 0; i < 2; i++) {
			String itemUuid = dataNode.getFields().getNodeFieldList("filesssss").getItems().get(i).getUuid();
			call(() -> server.client().downloadBinaryField(PROJECT_NAME, itemUuid, dataNode.getLanguage(), "binary"), HttpResponseStatus.NOT_FOUND);
		}
		for (int i = 0; i < 1; i++) {
			String itemUuid = dataNode.getFields().getNodeFieldList("sssss").getItems().get(i).getUuid();
			call(() -> server.client().downloadBinaryField(PROJECT_NAME, itemUuid, dataNode.getLanguage(), "binary"), HttpResponseStatus.NOT_FOUND);
		}
	}

	/**
	 * Test posting data to a form that has a mandatory, but inactive element
	 * @throws IOException
	 */
	@Test
	public void testPostDataIncompleteInactive() throws IOException {
		String uuid = createForm(inactiveForm);

		RequestBody requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", "Bla")))
				.build();

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language)).header("Referer", "ref").post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.code()).as("Response code").isGreaterThanOrEqualTo(200).isLessThan(300);

		assertSingleDataNode(uuid, dataNode -> {
			assertThat(dataNode.getFields().getStringField("input1").getString()).as("Data Node Field input1").isEqualTo("Bla");
			assertThat(dataNode.getFields().getStringField("input2")).as("Data Node Field input2").isNull();
			assertThat(dataNode.getVersion()).as("Data Node Version").isEqualTo("1.0");
		});
	}

	/**
	 * Test posting data to a form with an inactive element (data for the element must be ignored)
	 * @throws IOException
	 */
	@Test
	public void testPostDataInactive() throws IOException {
		String uuid = createForm(inactiveForm);

		RequestBody requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", "Bla")))
				.addFormDataPart("input2", "Bla")
				.build();

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language)).header("Referer", "ref").post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.code()).as("Response code").isGreaterThanOrEqualTo(200).isLessThan(300);

		assertSingleDataNode(uuid, dataNode -> {
			assertThat(dataNode.getFields().getStringField("input1").getString()).as("Data Node Field input1").isEqualTo("Bla");
			assertThat(dataNode.getFields().getStringField("input2")).as("Data Node Field input2").isNull();
			assertThat(dataNode.getVersion()).as("Data Node Version").isEqualTo("1.0");
		});
	}

	/**
	 * Test posting a file, which is not allowed
	 * @throws IOException
	 */
	@Test
	public void testPostFileNotAllowedFakeFiletype() throws IOException {
		FormsTestPlugin.instance.configuration.getFileUpload().setUseMagicByteCheck(true);
		FormsTestPlugin.instance.configuration.getFileUpload().setDefaultAllowed(Collections.singleton("json"));

		String uuid = createForm("filefield_allow_by_default.json");

		// try uploading an image (not allowed)
		RequestBody requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart(fileUploadKey("file1"), "fake-filename-actually-zip.json", requestBodyFromFile("file-uploads/test.zip"))
			.build();

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language)).header("Referer", "ref").post(requestBody).build();
		Response response = client().newCall(postRequest).execute();

		NodeResponse dataNode = assertSingleDataNode(uuid, node -> {
			String errors = node.getFields().getStringField("errors").getString();
			assertThat(errors).as("Errors").isNotEmpty();
		});

		// try again with real json file (allowed)
		requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart(fileUploadKey("file1"), "test.json", requestBodyFromFile("file-uploads/test.json"))
			.build();
		postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?formDataUuid=" + dataNode.getUuid() + "&lang=" + language)).header("Referer", "ref").post(requestBody).build();
		response = client().newCall(postRequest).execute();

		assertThat(response.isSuccessful()).as(String.format("Response is success %d (%s)", response.code(), response.message())).isTrue();
		assertSingleDataNode(uuid, node -> {
			String errors = node.getFields().getStringField("errors").getString();
			assertThat(errors).as("Errors").isEmpty();
		});
	}

	/**
	 * Test posting a file, which is not allowed
	 * @throws IOException
	 */
	@Test
	public void testPostFileNotAllowed() throws IOException {
		FormsTestPlugin.instance.configuration.getFileUpload().setUseMagicByteCheck(false);
		FormsTestPlugin.instance.configuration.getFileUpload().setDefaultAllowed(Collections.singleton("json"));
		String uuid = createForm("filefield_allow_image.json");

		// try uploading a json file (not allowed)
		RequestBody requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart(fileUploadKey("file1"), "filefield_allow_image.json", requestBodyFromFile("filefield_allow_image.json"))
			.build();

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language)).header("Referer", "ref").post(requestBody).build();
		Response response = client().newCall(postRequest).execute();

		NodeResponse dataNode = assertSingleDataNode(uuid, node -> {
			String errors = node.getFields().getStringField("errors").getString();
			assertThat(errors).as("Errors").isNotEmpty();
		});

		// try again with text file (allowed)
		requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart(fileUploadKey("file1"), "test.txt", RequestBody.create(MediaType.parse("text/html"), fromFile("file-uploads/test.txt")))
				.build();
		postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?formDataUuid=" + dataNode.getUuid() + "&lang=" + language)).header("Referer", "ref").post(requestBody).build();
		response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful()).as(String.format("Response is success %d (%s)", response.code(), response.message())).isTrue();

		assertSingleDataNode(uuid, node -> {
			String errors = node.getFields().getStringField("errors").getString();
			assertThat(errors).as("Errors").isEmpty();
		});
	}

	/**
	 * Test posting a file, which is not allowed by default
	 * @throws IOException
	 */
	@Test
	public void testPostFileNotAllowedByDefault() throws IOException {
		FormsTestPlugin.instance.configuration.getFileUpload().setUseMagicByteCheck(false);
		FormsTestPlugin.instance.configuration.getFileUpload().setDefaultAllowed(Collections.singleton("json"));
		String uuid = createForm("filefield_allow_by_default.json");

		// try uploading a json file (not allowed)
		RequestBody requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart(fileUploadKey("file1"), "admin_mail_element_mail.html", RequestBody.create(MediaType.parse("text/html"), fromFile("admin_mail_element_mail.html")))
			.build();

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language)).header("Referer", "ref").post(requestBody).build();
		Response response = client().newCall(postRequest).execute();

		NodeResponse dataNode = assertSingleDataNode(uuid, node -> {
			String errors = node.getFields().getStringField("errors").getString();
			assertThat(errors).as("Errors").isNotEmpty();
		});

		// try again with html file (allowed)
		requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formDataUuid", dataNode.getUuid())
				.addFormDataPart(fileUploadKey("file1"), "filefield_allow_by_default.json", RequestBody.create(MediaType.parse("application/json"), fromFile("filefield_allow_by_default.json")))
				.build();
		postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language + "&formDataUuid=" + dataNode.getUuid())).header("Referer", "ref").post(requestBody).build();
		response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful()).as(String.format("Response is success %d (%s)", response.code(), response.message())).isTrue();

		assertSingleDataNode(uuid, node -> {
			String errors = node.getFields().getStringField("errors").getString();
			assertThat(errors).as("Errors").isEmpty();
		});
	}

	/**
	 * Test usage of direct mailsource in Form and UserMailElement.
	 */
	@Test
	public void testMailTemplate() throws IOException, MessagingException {
		String uuid = createForm("mailsource.json");
		submit(uuid, true, false, false, language, "usermail1", "user@test.com");

		assertThat(greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 2))
			.as("Mail sent in time")
			.isTrue();

		MimeMessage[] messages = greenMail.getReceivedMessages();

		assertThat(messages.length)
			.as("Received messages")
			.isEqualTo(2);

		for (MimeMessage msg : messages) {
			String subject = msg.getSubject();
			String content = msg.getContent().toString().replaceAll("\\r", "");

			assertThat(subject).as("Mail Subject").contains("(%s)".formatted(language));

			System.out.println(content);

			assertThat(content.trim())
				.as(String.format("Mail content for %s", subject))
				.isEqualTo(String.format("Custom %s source, value: user@test.com", subject));
		}
	}

	/**
	 * Test the date format helper.
	 */
	@Test
	public void testDateFormat() throws IOException, MessagingException {
		String uuid = createForm("datefield.json");
		submit(uuid, true, false, false, language, "date1", "23.05.1970");
		assertThat(greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 1))
			.as("Mail sent in time")
			.isTrue();

		MimeMessage[] messages = greenMail.getReceivedMessages();

		assertThat(messages.length)
			.as("Received messages")
			.isEqualTo(1);

		String content = messages[0].getContent().toString().replaceAll("\\r", "");

		System.out.println(content);

		assertThat(content)
			.as("Mail content")
			.isEqualTo(fromFile("datefield.html"));
	}

	/**
	 * Verify that the admin email is taken from the {@link com.gentics.mesh.plugin.forms.model.AdminMailElement},
	 * and not from the configured mail in the form.
	 */
	@Test
	public void testAdminMailElement() throws IOException, MessagingException {
		String uuid = createForm("admin_mail_element.json");
		submit(uuid, true, false, false, language, "input1", "test input", "adminmail1", "Admin 1");

		assertThat(greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 1))
			.as("Mail sent in time")
			.isTrue();

		MimeMessage[] messages = greenMail.getReceivedMessages();

		assertThat(messages.length)
			.as("Received messages")
			.isEqualTo(1);

		List<String> recipients = Stream.of(messages[0].getRecipients(Message.RecipientType.TO))
			.map(Address::toString)
			.collect(Collectors.toList());

		assertThat(recipients)
			.as("Mail recipients")
			.containsExactlyInAnyOrder("admin1@green.mail");

		String content = messages[0].getContent().toString().replaceAll("\\r", "");

		assertThat(content)
			.as("Mail content")
			.isEqualTo(fromFile("admin_mail_element_mail.html"));
	}

	/**
	 * Verify that the admin emails are taken from the {@link com.gentics.mesh.plugin.forms.model.AdminMailElement},
	 * and not from the configured mail in the form.
	 */
	@Test
	public void testAdminMailElementMultiple() throws IOException, MessagingException {
		String uuid = createForm("admin_mail_element_multiselect.json");
		submit(uuid, true, false, false, language, "input1", "test input", "adminmail1", "Admin 1", "adminmail1", "Admin 3");

		assertThat(greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 1))
			.as("Mail sent in time")
			.isTrue();

		MimeMessage[] messages = greenMail.getReceivedMessages();

		assertThat(messages.length)
			.as("Received messages")
			.isEqualTo(2);

		List<String> recipients = Stream.of(messages[0].getRecipients(Message.RecipientType.TO))
			.map(Address::toString)
			.collect(Collectors.toList());

		assertThat(recipients)
			.as("Mail recipients")
			.containsExactlyInAnyOrder("admin1@green.mail", "admin3@green.mail");

		String content = messages[0].getContent().toString().replaceAll("\\r", "");

		assertThat(content)
			.as("Mail content")
			.isEqualTo(fromFile("admin_mail_element_mail_multiple.html"));
	}

	/**
	 * Verify that the selection of an {@link com.gentics.mesh.plugin.forms.model.AdminMailElement} survives a
	 * validate before the submit (SUP-20562): the validate response must keep the email address masked, and
	 * submitting the value returned by validate (as FormGen does) must send the admin mail to the selected address.
	 */
	@Test
	public void testAdminMailElementValidateThenSubmit() throws IOException, MessagingException {
		String uuid = createForm("admin_mail_element.json");

		Map<String, Object> selected = Map.of("identifier", "Admin 1", "displayName", "Admin 1");
		Request validateRequest = new Request.Builder()
			.url(projectUrl(String.format("/form/%s/validate?lang=%s", uuid, language))).header("Referer", "ref")
			.post(new MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("formdata",
				AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", "test input", "adminmail1", selected)))
				.build())
			.build();
		Response validateResponse = client().newCall(validateRequest).execute();
		assertThat(validateResponse.isSuccessful())
			.as(String.format("Response success %d (%s)", validateResponse.code(), validateResponse.message())).isTrue();
		String validateBody = validateResponse.body().string();

		assertThat(validateBody).as("Validate response").doesNotContain("admin1@green.mail");
		Object returnedValue = new JsonObject(validateBody).getJsonObject("properties").getJsonObject("adminmail1").getValue("value");
		assertThat(returnedValue).as("Returned admin mail value").isInstanceOf(JsonObject.class);
		assertThat(((JsonObject) returnedValue).getString("identifier")).as("Returned identifier").isEqualTo("Admin 1");

		Request submitRequest = new Request.Builder()
			.url(projectUrl(String.format("/form/%s/submit?lang=%s", uuid, language))).header("Referer", "ref")
			.post(new MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("formdata",
				AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null,
					Map.of("input1", "test input", "adminmail1", ((JsonObject) returnedValue).getMap())))
				.build())
			.build();
		Response submitResponse = client().newCall(submitRequest).execute();
		assertThat(submitResponse.isSuccessful())
			.as(String.format("Response success %d (%s)", submitResponse.code(), submitResponse.message())).isTrue();

		assertThat(greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 1))
			.as("Mail sent in time")
			.isTrue();

		List<String> recipients = Stream.of(greenMail.getReceivedMessages()[0].getRecipients(Message.RecipientType.TO))
			.map(Address::toString)
			.collect(Collectors.toList());

		assertThat(recipients)
			.as("Mail recipients")
			.containsExactly("admin1@green.mail");
	}

	/**
	 * Test if boolean elements which stored value is defined as "value" in the properties.
	 */
	@Test
	public void testBooleanWithValueValid() throws IOException, MessagingException {
		String uuid = createForm("boolean.json");
		ResponseWithCookies rs = submit(uuid, true, true, false, true, language,
			"checkbox1", "X");

		var rsBody = new JsonObject(rs.response.body().string());

		assertThat(rsBody.getBoolean("hasValidationErrors"))
			.as("Field errors on submit")
			.isFalse();
	}

	/**
	 * Test if boolean elements with empty stored value accept the FormGen fallback value "X".
	 */
	@Test
	public void testBooleanWithEmptyStoredValueValid() throws IOException, MessagingException {
		String uuid = createForm("boolean_empty_stored_value.json");
		ResponseWithCookies rs = submit(uuid, true, true, false, true, language,
			"checkbox1", "X");

		var rsBody = new JsonObject(rs.response.body().string());

		assertThat(rsBody.getBoolean("hasValidationErrors"))
			.as("Field errors on submit, was: " + rsBody.getJsonObject("properties"))
			.isFalse();
	}

	/**
	 * Test if boolean elements which stored value is defined as "value" in the properties.
	 */
	@Test
	public void testBooleanWithValueInvalid() throws IOException, MessagingException {
		String uuid = createForm("boolean.json");
		ResponseWithCookies rs = submit(uuid, true, true, false, true, language,
			"checkbox1", "Y");

		var rsBody = new JsonObject(rs.response.body().string());

		assertThat(rsBody.getBoolean("hasValidationErrors"))
			.as("Field errors on submit")
			.isTrue();

		var properties = rsBody.getJsonObject("properties");

		assertError(properties, "checkbox1", "Y", "validationMessage");

		var formDataUuid = rsBody.getString("formDataID");
		var formDataNode = getFormDataNode(formDataUuid);

		var fields = new JsonObject(formDataNode.getFields().toJson());


		properties = new JsonObject(fields.getString("errors"));

		assertError(properties, "checkbox1", "Y", "message");
	}

	/**
	 * Test if value list elements and checkboxes reject unexpected values.
	 */
	@Test
	public void testSelectionInvalidValues() throws IOException, MessagingException {
		String uuid = createForm("selection.json");
		ResponseWithCookies rs = submit(uuid, true, true, false, true, language,
			"checkbox1", "Y",
			"radiobuttons1", "r_Nope",
			"singleselect1", "s_Nope",
			"multiselect1", "m_1", "multiselect1", "m_Nope", "multiselect1", "m_3");

		var rsBody = new JsonObject(rs.response.body().string());

		assertThat(rsBody.getBoolean("hasValidationErrors"))
			.as("Field errors on submit")
			.isTrue();

		var properties = rsBody.getJsonObject("properties");

		assertError(properties, "checkbox1", "Y", "validationMessage");
		assertError(properties, "radiobuttons1", "r_Nope", "validationMessage");
		assertError(properties, "singleselect1", "s_Nope", "validationMessage");
		assertError(properties, "multiselect1", "m_Nope", "validationMessage");

		var formDataUuid = rsBody.getString("formDataID");
		var formDataNode = getFormDataNode(formDataUuid);

		var fields = new JsonObject(formDataNode.getFields().toJson());

		assertThat(fields.getMap())
			.as("Form data node fields")
			.containsOnlyKeys("multiselect1", "errors");

		assertThat(formDataNode.getFields().getStringFieldList("multiselect1").getItems())
			.as("Saved multiselect values")
			.containsExactly("m_1", "m_3");

		properties = new JsonObject(fields.getString("errors"));

		assertError(properties, "checkbox1", "Y", "message");
		assertError(properties, "radiobuttons1", "r_Nope", "message");
		assertError(properties, "singleselect1", "s_Nope", "message");
		assertError(properties, "multiselect1", "m_Nope", "message");
	}

	/**
	 * Check if the errors object contains an error message for the given field and value.
	 *
	 * @param properties The properties with errors.
	 * @param field The erroneous field.
	 * @param value The invalid value for the field.
	 */
	private void assertError(JsonObject properties, String field, String value, String messageKey) {
		String expectedMessage = Strings.CI.equals(language, "en") ? "The value \"%s\" is not allowed for \"%s\"."
				: "Il valore \"%s\" non è consentito per \"%s\".";
		assertThat(properties.getJsonObject(field).getString(messageKey))
			.as("Error for field \"%s\"".formatted(field))
			.isEqualTo(expectedMessage.formatted(value, field));
	}

	/**
	 * Test rendering of selection elements for mails.
	 */
	@Test
	public void testSelectionWithMail() throws IOException, MessagingException {
		String uuid = createForm("selection_with_mail.json");
		submit(uuid, true, false, false, language,
			"checkbox1", "X",
			"radiobuttons1", "r_2",
			"singleselect1", "s_1",
			"multiselect1", "m_1", "multiselect1", "m_2", "multiselect1", "m_3");

		assertThat(greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 1))
			.as("Mail sent in time")
			.isTrue();

		MimeMessage[] messages = greenMail.getReceivedMessages();

		assertThat(messages.length)
			.as("Received messages")
			.isEqualTo(1);

		String content = messages[0].getContent().toString().replaceAll("\\r", "");

		System.out.println(content);

		assertThat(content)
			.as("Mail content")
			.isEqualTo(fromFile("selection_with_mail.html"));
	}

	/**
	 * Test rendering for checkbox elements for mails.
	 */
	@Test
	public void testEmptySelectionWithMail() throws IOException, MessagingException {
		String uuid = createForm("selection_with_mail.json");
		submit(uuid, true, false, false, language,
			// The body must contain at least one field
			"checkbox1", "X");

		assertThat(greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 1))
			.as("Mail sent in time")
			.isTrue();

		MimeMessage[] messages = greenMail.getReceivedMessages();

		assertThat(messages.length)
			.as("Received messages")
			.isEqualTo(1);

		String content = messages[0].getContent().toString().replaceAll("\\r", "");

		System.out.println(content);

		assertThat(content)
			.as("Mail content")
			.isEqualTo(fromFile("empty_selection_with_mail.html"));
	}

	@Test
	public void testCheckboxWithMail() throws IOException, MessagingException {
		String uuid = createForm("selection_with_mail.json");
		submit(uuid, true, false, false, language,
			"radiobuttons1", "r_2",
			"singleselect1", "s_1",
			"multiselect1", "m_1", "multiselect1", "m_2", "multiselect1", "m_3");

		assertThat(greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 1))
			.as("Mail sent in time")
			.isTrue();

		MimeMessage[] messages = greenMail.getReceivedMessages();

		assertThat(messages.length)
			.as("Received messages")
			.isEqualTo(1);

		String content = messages[0].getContent().toString().replaceAll("\\r", "");

		System.out.println(content);

		assertThat(content)
			.as("Mail content")
			.isEqualTo(fromFile("selection_with_mail_unchecked_checkbox.html"));
	}

	/**
	 * Test rendering posted files for mails.
	 */
	@Test
	public void testPostFileWithEmailDefaultBaseUrl() throws MessagingException, IOException {
		doTestPostFileWithMail(
			"filefield_with_mail.json",
			"/api/v2/testproject/plugins/forms/forms/%s/data/%s/binary/file1", true);
	}

	@Test
	public void testPostFileWithEmailCustomBaseUrl() throws MessagingException, IOException {
		doTestPostFileWithMail(
			"filefield_with_mail_custom_download_url.json",
			"http://cms.domain/editor/#proxy/CNPortletapp/rest/form/1/data/%s/binary/file1", false);
	}

	private void doTestPostFileWithMail(String formDefinition, String expectedLinkFormat, boolean addFormUuid) throws IOException, MessagingException {
		Pair<String, String> uuids = doPostFile(formDefinition);

		boolean mailSent = greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 1);

		assertThat(mailSent)
			.as("Email sent in time")
			.isTrue();

		MimeMessage[] messages = greenMail.getReceivedMessages();

		assertThat(messages.length)
			.as("Received messages")
			.isEqualTo(1);

		MimeMultipart content = (MimeMultipart) messages[0].getContent();

		// Mail must contain the message from testmail.hbs and the file as an attachment.
		assertThat(content.getCount())
			.as("Number of parts")
			.isEqualTo(2);

		BodyPart part = content.getBodyPart(0);

		String expectedLink = addFormUuid
			? String.format(expectedLinkFormat, uuids.getLeft(), uuids.getRight())
			: String.format(expectedLinkFormat, uuids.getRight());

		assertThat(part.getContent().toString().trim())
			.as("Message")
			.isEqualTo(expectedLink);

		part = content.getBodyPart(1);

		InputStream fileContents = (InputStream) part.getContent();

		// doPostFile() will post the JSON file containing the form definition.
		assertThat(IOUtils.toString(fileContents, "utf-8"))
			.as("Attached file")
			.isEqualTo(fromFile(formDefinition));
	}

	/**
	 * Test that the value of a posted file rendered in a mail is the file name.
	 */
	@Test
	public void testPostFileWithEmailFileName() throws MessagingException, IOException {
		doPostFile("filefield_with_mail_filename.json");

		assertMailMessageWithAttachments("filefield_with_mail_filename.json", 1);
	}

	/**
	 * Test that the value of posted files of a multi file element rendered in a mail is the list of file names.
	 */
	@Test
	public void testPostMultiFileWithEmailFileName() throws MessagingException, IOException {
		String uuid = createForm("multifilefield_with_mail_filename.json");
		List<String> filesToPost = Arrays.asList("list1.json", "list2.json");

		MultipartBody.Builder requestBody = new MultipartBody.Builder().setType(MultipartBody.FORM);
		List<Map<String, Object>> formDataFiles = new ArrayList<>();
		for (int i = 0; i < filesToPost.size(); i++) {
			requestBody.addFormDataPart(fileUploadKey("file1", i), filesToPost.get(i), requestBodyFromFile(filesToPost.get(i)));
			formDataFiles.add(getFileData(filesToPost.get(i)));
		}
		requestBody.addFormDataPart("formdata", makeFormdataMultipart(uuid, null, Map.of("file1", formDataFiles)));

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang="+language)).header("Referer", "ref").post(requestBody.build()).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();

		assertMailMessageWithAttachments("list1.json\nlist2.json", filesToPost.size());
	}

	/**
	 * Assert that exactly one mail was sent, which consists of the expected message (rendered from testmail_filename.hbs)
	 * and the given number of attachments.
	 *
	 * @param expectedMessage expected message
	 * @param attachments expected number of attachments
	 */
	private void assertMailMessageWithAttachments(String expectedMessage, int attachments) throws IOException, MessagingException {
		assertThat(greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 1))
			.as("Email sent in time")
			.isTrue();

		MimeMessage[] messages = greenMail.getReceivedMessages();

		assertThat(messages.length)
			.as("Received messages")
			.isEqualTo(1);

		MimeMultipart content = (MimeMultipart) messages[0].getContent();

		// Mail must contain the message from testmail_filename.hbs and the files as attachments.
		assertThat(content.getCount())
			.as("Number of parts")
			.isEqualTo(1 + attachments);

		assertThat(content.getBodyPart(0).getContent().toString().replaceAll("\\r", "").trim())
			.as("Message")
			.isEqualTo(expectedMessage);
	}

	/**
	 * Test that trying to send an admin mail without admin mail template configured will log an error message.
	 * @throws IOException
	 */
	@Test
	public void testPostAdminMailNoTemplate() throws IOException {
		LoggerContext lc = (LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
		ch.qos.logback.classic.Logger logger = lc.getLogger(ROOT_LOGGER_NAME);

		@SuppressWarnings("unchecked")
		Appender<ILoggingEvent> appender = mock(Appender.class);
		try {
			logger.addAppender(appender);
			// create the form
			String uuid = createForm("adminmail_notemplate.json", true, true);

			// post data
			RequestBody requestBody = new MultipartBody.Builder()
					.setType(MultipartBody.FORM)
					.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", "someValue")))
					.build();
			Pair<Response, Optional<Cookie>> pair = postToForm(uuid, requestBody);
			assertOk(pair.getLeft());

			ArgumentCaptor<ILoggingEvent> argument = ArgumentCaptor.forClass(ILoggingEvent.class);
			verify(appender, atLeastOnce()).doAppend(argument.capture());
			Optional<ILoggingEvent> firstError = argument.getAllValues().stream()
					.filter(event -> Objects.equals(event.getLevel(), Level.ERROR)).findFirst();
			assertThat(firstError).as("Logging Event in level ERROR").isNotEmpty();
			assertThat(firstError.get()).as("Logging Event").hasFieldOrPropertyWithValue("level", Level.ERROR)
					.hasFieldOrPropertyWithValue("formattedMessage",
							"Could not send admin mail for form Form without admin mail template, because no template configuration was found (template must be either configured in config.yml as \"adminMailTemplate\" or set in the form as \"mailtemp\").");
		} finally {
			logger.detachAppender(appender);
		}
	}

	private Pair<String, String> doPostFile(String formFile, String... moreFiles) throws IOException {
		return doPostFile(false, formFile, moreFiles);
	}

	private Pair<String, String> doPostFile(boolean forceMulti, String formFile, String... moreFiles) throws IOException {
		String uuid = createForm(formFile);
		boolean multi = forceMulti | moreFiles.length > 0;

		MultipartBody.Builder requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart(fileUploadKey("file1") + (multi ? "[0]" : ""), formFile, requestBodyFromFile(formFile));
		List<Map<String, Object>> formDataFiles = new ArrayList<>();
		formDataFiles.add(getFileData(formFile));

		for (int i = 0; i < moreFiles.length; i++) {
			requestBody.addFormDataPart(fileUploadKey("file1") + "[" + (i+1) + "]", moreFiles[i], requestBodyFromFile(moreFiles[i]));
			formDataFiles.add(getFileData(moreFiles[i]));
		}

		// decide what to send
		Object file1Data = multi ? formDataFiles : formDataFiles.get(0);

		requestBody.addFormDataPart("formdata", makeFormdataMultipart(uuid, null, Map.of("file1", file1Data)));

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang="+language)).header("Referer", "ref").post(requestBody.build()).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();

		NodeResponse dataNode = assertSingleDataNode(uuid, node -> {/* Nothing more to assert on data node */});
		MeshBinaryResponse download;
		Buffer buffer;
		if (!multi) {
			String itemUuid = dataNode.getFields().getNodeField("file1").getUuid();
			download = call(() -> server.client().downloadBinaryField(PROJECT_NAME, itemUuid, dataNode.getLanguage(), "binary"));
			assertThat(download.getFilename()).as("Filename").isEqualTo(formFile);

			buffer = RxUtil.readEntireData(download.getFlowable()).blockingGet();
			assertThat(buffer.toString()).as("File contents").isEqualTo(fromFile(formFile));
		} else {
			List<String> allFiles = Stream.of(Stream.of(formFile), Arrays.stream(moreFiles)).flatMap(Function.identity()).collect(Collectors.toList());
			for (int i = 0; i < allFiles.size(); i++) {
				String itemUuid = dataNode.getFields().getNodeFieldList("file1").getItems().get(i).getUuid();
				download = call(() -> server.client().downloadBinaryField(PROJECT_NAME, itemUuid, dataNode.getLanguage(), "binary"));
				assertThat(download.getFilename()).as("Filename").isEqualTo(allFiles.get(i));

				buffer = RxUtil.readEntireData(download.getFlowable()).blockingGet();
				assertThat(buffer.toString()).as("File contents").isEqualTo(fromFile(allFiles.get(i)));
			}
		}
		return Pair.of(uuid, dataNode.getUuid());
	}

	/**
	 * Test updating posted data
	 * @throws IOException
	 */
	@Test
	public void testUpdatePostedData() throws IOException {
		String uuid = createForm(inputFieldForm);

		RequestBody requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", "")))
				.build();
		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language)).header("Referer", "ref").post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		Optional<Cookie> cookie = Cookie.parseAll(postRequest.url(), response.headers()).stream().filter(c -> FormDataService.COOKIE_NAME_DATA.equals(c.name()))
				.findFirst();
		assertThat(cookie).as("Cookie").isPresent();
		String formDataUuid = cookie.get().value();

		requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, formDataUuid, Map.of("input1", "someValue")))
				.build();
		postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?formDataUuid=" + formDataUuid + "&lang=" + language)).header("Referer", "ref")
				.post(requestBody).build();
		response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.code()).as("Response code").isGreaterThanOrEqualTo(200).isLessThan(300);

		assertSingleDataNode(uuid, dataNode -> {
			assertThat(dataNode.getFields().getStringField("input1").getString()).as("Data Node Field").isEqualTo("someValue");
			assertThat(dataNode.getVersion()).as("Data Node Version").isEqualTo("1.0");
		});
	}

	/**
	 * Test loading form data
	 * @throws IOException
	 */
	@Test
	public void testLoadFormData() throws IOException {
		String uuid = createForm(inputFieldForm);

		for (String value : Arrays.asList("one", "two", "three")) {
			RequestBody requestBody = new MultipartBody.Builder()
					.setType(MultipartBody.FORM)
					.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", value)))
					.build();
			Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit")).post(requestBody).build();
			client().newCall(postRequest).execute();
		}

		List<NodeResponse> dataNodes = getFormDataNodes(uuid);

		for (NodeResponse nodeResponse : dataNodes) {
			Request loadRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?formDataUuid=" + nodeResponse.getUuid())).get().build();
			Response response = client().newCall(loadRequest).execute();
			assertThat(response.code())
				.as("Published form data must not be readable")
				.isEqualTo(HttpResponseStatus.NOT_FOUND.code());
		}
	}

	/**
	 * Test using the custom element
	 * @throws IOException
	 */
	@Test
	@Ignore("Custom config is not applicable for the vanilla Forms 3rd gen")
	public void testCustomElement() throws IOException {
		String uuid = createForm("custom.json");

		RequestBody requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("custom1", "someValue")))
				.build();

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language)).header("Referer", "ref").post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();

		assertSingleDataNode(uuid, dataNode -> {
			assertThat(dataNode.getFields()).as("Data Node Fields").isNotNull();
			assertThat(dataNode.getFields().getStringField("custom1")).as("Data Node Field").isNotNull();
			assertThat(dataNode.getFields().getStringField("custom1").getString()).as("Data Node Field").isEqualTo("custom someValue");
			assertThat(dataNode.getVersion()).as("Data Node Version").isEqualTo("1.0");
		});

		Request renderRequest = new Request.Builder().url(projectUrl("/forms/" + uuid)).header("Accept", "text/html").get().build();
		Response renderResponse = client().newCall(renderRequest).execute();
		assertThat(renderResponse.isSuccessful()).as(String.format("Response success %d (%s)", renderResponse.code(), renderResponse.message())).isTrue();

		assertThat(renderResponse.body().string()).as("Rendered form").isEqualTo(fromFile("custom.html"));
	}

	/**
	 * Test using the custom element
	 * @throws IOException
	 */
	@Test
	@Ignore("Custom config is not applicable for the vanilla Forms 3rd gen")
	public void testCustomConfigElement() throws IOException {
		String uuid = createForm("customconfig.json");

		RequestBody requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("customconfig1", "someValue")))
				.build();

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language)).header("Referer", "ref").post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();

		assertSingleDataNode(uuid, dataNode -> {
			assertThat(dataNode.getFields()).as("Data Node Fields").isNotNull();
			assertThat(dataNode.getFields().getStringField("customconfig1")).as("Data Node Field").isNotNull();
			assertThat(dataNode.getFields().getStringField("customconfig1").getString()).as("Data Node Field").isEqualTo("custom someValue");
			assertThat(dataNode.getVersion()).as("Data Node Version").isEqualTo("1.0");
		});

		Request renderRequest = new Request.Builder().url(projectUrl("/forms/" + uuid)).header("Accept", "text/html").get().build();
		Response renderResponse = client().newCall(renderRequest).execute();
		assertThat(renderResponse.isSuccessful()).as(String.format("Response success %d (%s)", renderResponse.code(), renderResponse.message())).isTrue();

		assertThat(renderResponse.body().string()).as("Rendered form").isEqualTo(fromFile("customconfig.html"));
	}

	@Test
	public void testPostDataWithoutPublish() throws Exception {
		String uuid = createForm(inputFieldForm);

		RequestBody requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", "someValue")))
			.build();

		Request postRequest = new Request.Builder()
			.url(projectUrl("/form/" + uuid + "/save?lang=" + language))
			.header("Referer", "ref")
			.post(requestBody)
			.build();
		client().newCall(postRequest).execute();

		NodeResponse dataNode = assertSingleDataNode(uuid, node -> {
			assertThat(node.getFields().getStringField("input1").getString()).as("Data Node Field").isEqualTo("someValue");
			assertThat(node.getVersion()).as("Data Node Version").isEqualTo("0.1");
		});

		// Empty update to publish
		requestBody = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, dataNode.getUuid(), Map.of("input1", "someValue")))
			.build();
		postRequest = new Request.Builder()
			.url(projectUrl("/form/" + uuid + "/submit?lang=" + language + "&formDataUuid=" + dataNode.getUuid()))
			.header("Referer", "ref")
			.post(requestBody)
			.build();
		client().newCall(postRequest).execute();

		assertSingleDataNode(uuid, node -> {
			assertThat(node.getFields().getStringField("input1").getString()).as("Data Node Field").isEqualTo("someValue");
			assertThat(node.getVersion()).as("Data Node Version").isEqualTo("1.0");
		});
	}

	/**
	 * Test posting data to an offline form
	 * @throws IOException
	 */
	@Test
	public void testPostingToOfflineForm() throws IOException {
		String uuid = createForm("create.json", true, true);

		// set form offline
		FormOnlineResponse formOnlineResponse = setFormOffline(uuid, language, true, true);
		assertThat(formOnlineResponse).as("Response").isNotNull();
		assertThat(formOnlineResponse.isOnline()).as("Form is online").isFalse();

		// post data (expected to not succeed)
		RequestBody requestBody = new MultipartBody.Builder().setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", "bla"))).build();
		okio.Buffer buffer = new okio.Buffer();
		requestBody.writeTo(buffer);
		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language))
				.header("Referer", "ref").post(requestBody).build();
		Response postResponse = client().newCall(postRequest).execute();
		assertThat(postResponse.isSuccessful())
				.as(String.format("Response success %d (%s)", postResponse.code(), postResponse.message())).isFalse();
		assertThat(postResponse.code()).as("Response code").isEqualTo(404);
	}

	/**
	 * Test whether a mandatory field is ignored for validation when inside a
	 * conditional container which condition is not met.
	 */
	@Test
	public void testConditionalContainerSkipValidation() throws IOException {
		String uuid = createForm("conditional_container.json", true, true);

		// The submit() method already checks if the request was successful. No further assertions needed here.
		submit(uuid, true, false, false, false, language, "checked_input", "ignore_container_contents");
	}

	/**
	 * Test whether validation failed because the mandatory element inside the
	 * conditional container is missing.
	 */
	@Test
	@Ignore("No conditional containers in Forms 3rd gen")
	public void testConditionalContainerPerformValidation() throws IOException {
		String uuid = createForm("conditional_container.json", true, true);
		ResponseWithCookies rs = submit(uuid, true, language, "checked_input", "process_conditional_container");
		FormData postResponse = JsonUtil.readValue(rs.response.body().string(), FormData.class);
		JsonObject savedDataFields = loadNode(postResponse.getFormDataID()).map(node -> new JsonObject(node.getFields().toJson())).get();

		assertThat(savedDataFields.fieldNames())
			.as("Saved elements")
			.containsOnly("checked_input", "errors");

		assertThat(savedDataFields.stream().filter(e -> JsonObject.class.cast(e.getValue()).containsKey("validationMessage")).map(e -> e.getKey()).collect(Collectors.toList()))
			.as("Validation errors")
			.containsOnly("conditional_input", "conditional_file", "mandatory_group");
	}

	/**
	 * Test whether validation is skipped using nested conditional containers.
	 */
	@Test
	public void testNestedConditionalContainerSkipValidation() throws IOException {
		String uuid = createForm("nested_conditional_container.json", true, true);

		// The submit() method already checks if the request was successful. No further assertions needed here.
		submit(uuid, true, false, false, false, language,
			"checked_input_outer", "ignore_container_contents",
			"checked_input_inner", "process_conditional_container");
	}

	/**
	 * Test whether validation failed because the mandatory element inside the
	 * conditional containers is missing.
	 */
	@Test
	@Ignore("Need a rewrite away of ConditionalContainer")
	public void testNestedConditionalContainerPerformValidation() throws IOException {
		String uuid = createForm("nested_conditional_container.json", true, true);
		ResponseWithCookies rs = submit(uuid, true, language,
			"checked_input_inner", "process_conditional_container",
			"checked_input_outer", "process_conditional_container");
		FormData postResponse = JsonUtil.readValue(rs.response.body().string(), FormData.class);
		JsonObject savedDataFields = loadNode(postResponse.getFormDataID()).map(node -> new JsonObject(node.getFields().toJson())).get();

		assertThat(savedDataFields.fieldNames())
			.as("Saved elements")
			.containsOnly("checked_input_inner", "checked_input_outer", "errors");
		assertThat(savedDataFields.getString("errors")).isNotEmpty();
		assertThat(new JsonObject(savedDataFields.getString("errors")).fieldNames())
			.as("Validation errors")
			.containsOnly("conditional_input");
	}

	/**
	 * Test that elements inside a conditional container are not saved, when the
	 * checked element is not set to the expected value.
	 */
	@Test
	@Ignore("Need a rewrite away of ConditionalContainer")
	public void testConditionalContainerSkipSave() throws IOException {
		String formDefinition = "conditional_container.json";
		String uuid = createForm(formDefinition, true, true);
		String[] data = new String[] {
			"checked_input", "ignore_container_contents",
			"normal_input", "test value",
			"conditional_input", "this should not be saved",
			"mandatory_group_input", "this should also not be saved"
		};
		MultipartBody.Builder body = new MultipartBody.Builder()
			.setType(MultipartBody.FORM);
		FormData formData = AbstractFormsPluginIntegrationTest.makeFormdata(uuid, null, Map.of());

		for (int ii = 0; ii < data.length; ii++) {
			String field = data[ii++];
			String value = ii < data.length ? data[ii] : "";

			formData.getProperties().put(field, new FormDataProperty().setValue(value));
		}
		body.addFormDataPart("formdata", JsonUtil.toJson(formData));
		body.addFormDataPart(fileUploadKey("conditional_file"), formDefinition, requestBodyFromFile(formDefinition));

		Request.Builder requestBuilder = new Request.Builder()
			.url(projectUrl(String.format("/form/%s/submit?lang=%s", uuid, language)))
			.header("Referer", "ref");

		Request postRequest = requestBuilder.post(body.build()).build();
		Response response = client().newCall(postRequest).execute();

		assertThat(response.isSuccessful())
			.as(String.format("Response success %d (%s)", response.code(), response.message()))
			.isTrue();

		assertThat(response.code())
			.as("Response code")
			.isEqualTo(HttpResponseStatus.OK.code());

		ResponseWithCookies rs = new ResponseWithCookies(response, Cookie.parseAll(postRequest.url(), response.headers()));

		FormData postResponse = JsonUtil.readValue(rs.response.body().string(), FormData.class);
		JsonObject savedDataFields = loadNode(postResponse.getFormDataID()).map(node -> new JsonObject(node.getFields().toJson())).get();

		assertThat(savedDataFields)
			.as("Saved elements")
			.containsOnly(
				Pair.of("normal_input", "test value"),
				Pair.of("checked_input", "ignore_container_contents"),
				Pair.of("errors", ""));
	}

	@Test
	public void testConditionalContainerSkipInMail() throws IOException, MessagingException, InterruptedException {
		String uuid = createForm("conditional_container.json", true, true);

		ResponseWithCookies rs = submit(uuid, true,language,
			"checked_input", "ignore_container_contents",
			"normal_input", "test value",
			"conditional_input", "this should not be saved");

		assertThat(greenMail.waitForIncomingEmail(MAIL_TIMEOUT, 1))
			.as("Mail sent in time")
			.isTrue();

		MimeMessage[] messages = greenMail.getReceivedMessages();

		assertThat(messages.length)
			.as("Received messages")
			.isEqualTo(1);

		String content = messages[0].getContent().toString().replaceAll("\\r", "");

		System.out.println(content);

		assertThat(content)
			.as("Mail content")
			.isEqualTo(fromFile("conditional_container_mail.html"));
	}

	/**
	 * Test that elements inside a conditional container are saved, when the
	 * checked element is set to the expected value.
	 */
	@Test
	@Ignore("No conditional container in Forms 3rd gen")
	public void testConditionalContainerPerformSave() throws IOException {
		String formDefinition = "conditional_container.json";
		String uuid = createForm(formDefinition, true, true);
		String[] data = new String[] {
			"checked_input", "process_conditional_container",
			"normal_input", "test value",
			"conditional_input", "this should be saved",
			"mandatory_group_input", "this should also be saved"
		};
		MultipartBody.Builder body = new MultipartBody.Builder()
			.setType(MultipartBody.FORM);
		FormData formData = AbstractFormsPluginIntegrationTest.makeFormdata(uuid, null, Map.of());

		for (int ii = 0; ii < data.length; ii++) {
			String field = data[ii++];
			String value = ii < data.length ? data[ii] : "";

			formData.getProperties().put(field, new FormDataProperty().setValue(value));
		}
		body.addFormDataPart("formdata", JsonUtil.toJson(formData));
		body.addFormDataPart(fileUploadKey("conditional_file"), formDefinition, requestBodyFromFile(formDefinition));

		Request.Builder requestBuilder = new Request.Builder()
			.url(projectUrl("/form/" + uuid + "/submit?lang=" + language))
			.header("Referer", "ref");

		Request postRequest = requestBuilder.post(body.build()).build();
		Response response = client().newCall(postRequest).execute();

		assertThat(response.isSuccessful())
			.as(String.format("Response success %d (%s)", response.code(), response.message()))
			.isTrue();

		assertThat(response.code())
			.as("Response code")
			.isEqualTo(HttpResponseStatus.OK.code());

		ResponseWithCookies rs = new ResponseWithCookies(response, Cookie.parseAll(postRequest.url(), response.headers()));

		FormData postResponse = JsonUtil.readValue(rs.response.body().string(), FormData.class);
		JsonObject savedDataFields = loadNode(postResponse.getFormDataID()).map(node -> new JsonObject(node.getFields().toJson())).get();

		assertThat(savedDataFields.fieldNames())
			.as("Saved elements contains mandatory file")
			.contains("conditional_file");

		// Check for the uploaded file separately, since the other fields are just normal string comparisons.
		assertThat(savedDataFields.remove("conditional_file"))
			.as("Conditional file")
			.matches(f -> ((JsonObject) f).getString("fileName").equals("conditional_container.json"));

		assertThat(savedDataFields)
			.as("Saved elements")
			.containsOnly(
				Pair.of("normal_input", "test value"),
				Pair.of("checked_input", "process_conditional_container"),
				Pair.of("conditional_input", "this should be saved"),
				Pair.of("mandatory_group_input", "this should also be saved"),
				Pair.of("errors", ""));
	}

	/**
	 * Test redirect to language specific success url
	 * @throws IOException
	 */
	@Test
	@Ignore("Redefine the redirection cases")
	public void testSuccessUrl() throws IOException {
		String uuid = createMultilanguageForm("successurl_%s.json".formatted(language));

		RequestBody requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", "bla")))
				.build();
		okio.Buffer buffer = new okio.Buffer();
		requestBody.writeTo(buffer);

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language)).header("Referer", "ref")
			.post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isRedirect()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();

		String expectedLocation;
		switch (language) {
		case "en":
			expectedLocation = "/thanks";
			break;
		case "it":
			expectedLocation = "/grazie";
			break;
		default:
			expectedLocation = "unknown";
			break;
		}

		assertThat(response.header("Location")).as("Location Header").isEqualTo(expectedLocation);
	}

	/**
	 * Test redirect to language specific success url when posting to an existing form data node
	 * @throws IOException
	 */
	@Test
	@Ignore("Redefine the redirection cases")
	public void testSuccessUrlOnUpdate() throws IOException {
		String uuid = createMultilanguageForm("successurl_%s.json".formatted(language));

		RequestBody requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, null, Map.of("input1", "")))
				.build();

		Request postRequest = new Request.Builder().url(projectUrl("/form/" + uuid + "/submit?lang=" + language)).header("Referer", "ref").post(requestBody).build();
		Response response = client().newCall(postRequest).execute();

		Optional<Cookie> cookie = Cookie.parseAll(postRequest.url(), response.headers()).stream().filter(c -> FormDataService.COOKIE_NAME_DATA.equals(c.name()))
				.findFirst();
		assertThat(cookie).as("Cookie").isPresent();
		String formDataUuid = cookie.get().value();

		requestBody = new MultipartBody.Builder()
				.setType(MultipartBody.FORM)
				.addFormDataPart("formdata", AbstractFormsPluginIntegrationTest.makeFormdataMultipart(uuid, formDataUuid, Map.of("input1", "bla")))
				.build();
		okio.Buffer buffer = new okio.Buffer();
		requestBody.writeTo(buffer);

		postRequest = new Request.Builder()
				.url(projectUrl("/form/" + uuid + "/save?formDataUuid=" + formDataUuid + "&lang=" + language))
				.header("Referer", "ref").post(requestBody).build();
		response = client().newCall(postRequest).execute();
		
		postRequest = new Request.Builder()
				.url(projectUrl("/form/" + uuid + "/submit?formDataUuid=" + formDataUuid + "&lang=" + language))
				.header("Referer", "ref").post(requestBody).build();
		response = client().newCall(postRequest).execute();
		assertThat(response.isRedirect()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();

		String expectedLocation;
		switch (language) {
		case "en":
			expectedLocation = "/thanks";
			break;
		case "it":
			expectedLocation = "/grazie";
			break;
		default:
			expectedLocation = "unknown";
			break;
		}

		assertThat(response.header("Location")).as("Location Header").isEqualTo(expectedLocation);
	}

	@Test
	public void testValidateBinary() throws IOException {
		String formUuid = createForm("filefield.json");

		String formdata = AbstractFormsPluginIntegrationTest.makeFormdataMultipart(formUuid, null,
				Map.of("file1", Map.of("fileName", "bla.png", "size", 100000, "type", "image/png", "value",
						"mesh(not uploaded yet): 0fd5c224-5394-47d2-86db-f4b7f77ecf35")));

		RequestBody requestBody = new MultipartBody.Builder().setType(MultipartBody.FORM)
				.addFormDataPart("formdata", formdata).build();

		okio.Buffer buffer = new okio.Buffer();
		requestBody.writeTo(buffer);

		Request postRequest = new Request.Builder()
				.url(projectUrl(String.format("/form/%s/validate?lang=%s", formUuid, "de"))).header("Referer", "ref")
				.post(requestBody).build();
		Response response = client().newCall(postRequest).execute();
		assertThat(response.isSuccessful())
				.as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.code()).as("Response code").isGreaterThanOrEqualTo(200).isLessThan(300);

		// we expect no validation errors
		JsonObject body = new JsonObject(response.body().string());
		assertThat(body.getBoolean("hasValidationErrors")).as("Has validation errors").isEqualTo(false);

		// we expect the sent value back
		assertThat(body.getJsonObject("properties")).as("Properties").isNotNull();
		assertThat(body.getJsonObject("properties").getJsonObject("file1")).as("File1 property").isNotNull();
		assertThat(body.getJsonObject("properties").getJsonObject("file1").getJsonObject("value")).as("File1 value")
				.isNotNull().contains(Map.entry("fileName", "bla.png"), Map.entry("size", 100000),
						Map.entry("type", "image/png"),
						Map.entry("value", "mesh(not uploaded yet): 0fd5c224-5394-47d2-86db-f4b7f77ecf35"));
	}

	/**
	 * Post the given body to the form
	 * @param uuid form uuid
	 * @param body post body
	 * @return response
	 * @throws IOException
	 */
	protected Pair<Response, Optional<Cookie>> postToForm(String uuid, RequestBody body) throws IOException {
		Request postRequest = new Request.Builder()
				.url(HttpUrl.get(projectUrl("/form/" + uuid + "/submit?lang="+language))
					.newBuilder().build())
				.header("Referer", "ref")
				.post(body)
				.build();
		Response response = client().newCall(postRequest).execute();
		Optional<Cookie> cookie = Cookie.parseAll(postRequest.url(), response.headers()).stream().filter(c -> FormDataService.COOKIE_NAME_DATA.equals(c.name()))
				.findFirst();

		return Pair.of(response, cookie);
	}

	/**
	 * Assert that the response is a redirect to "ref"
	 * @param response response
	 */
	protected void assertRedirect(Response response) {
		assertThat(response.isRedirect()).as(String.format("Response redirect %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.header("Location")).as("Location Header").isEqualTo("ref");
	}

	/**
	 * Assert that the response is 205 (Reset Content)
	 * @param response response
	 */
	protected void assertOk(Response response) {
		assertThat(response.isSuccessful()).as(String.format("Response success %d (%s)", response.code(), response.message())).isTrue();
		assertThat(response.code()).as("Response code").isGreaterThanOrEqualTo(200).isLessThan(300);
	}

	/**
	 * Assert that there is a single data node for the form
	 * @param formUuid form uuid
	 * @param asserter optional asserter for the data node
	 * @return data node
	 */
	protected NodeResponse assertSingleDataNode(String formUuid, Consumer<NodeResponse> asserter) {
		NodeResponse dataNode = getSingleFormDataNode(formUuid, language, "en");

		if (asserter != null) {
			asserter.accept(dataNode);
		}

		return dataNode;
	}
}
