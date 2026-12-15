package com.gentics.mesh.plugin.forms.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.inject.Inject;
import javax.inject.Singleton;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.gentics.mesh.core.rest.node.NodeResponse;
import com.gentics.mesh.core.rest.node.field.NodeField;
import com.gentics.mesh.core.rest.node.field.NodeFieldListItem;
import com.gentics.mesh.core.rest.node.field.impl.StringFieldImpl;
import com.gentics.mesh.core.rest.node.field.list.NodeFieldList;
import com.gentics.mesh.core.rest.node.field.list.impl.NodeFieldListImpl;
import com.gentics.mesh.json.JsonUtil;
import com.gentics.mesh.parameter.NodeParameters;
import com.gentics.mesh.parameter.client.NodeParametersImpl;
import com.gentics.mesh.plugin.PluginContext;
import com.gentics.mesh.plugin.common.TemplateWrapper;
import com.gentics.mesh.plugin.common.dagger.AdminClient;
import com.gentics.mesh.plugin.common.service.RenderService;
import com.gentics.mesh.plugin.common.util.ParameterUtil;
import com.gentics.mesh.plugin.env.PluginEnvironment;
import com.gentics.mesh.plugin.forms.config.FormsConfig;
import com.gentics.mesh.plugin.forms.config.MailOptions;
import com.gentics.mesh.plugin.forms.model.AdminMailElement;
import com.gentics.mesh.plugin.forms.model.BinaryElement;
import com.gentics.mesh.plugin.forms.model.Form;
import com.gentics.mesh.plugin.forms.model.FormtypeConfigsModel;
import com.gentics.mesh.plugin.forms.model.UsermailElement;
import com.gentics.mesh.plugin.forms.util.RxUtil;
import com.gentics.mesh.rest.client.MeshRestClient;

import io.reactivex.Observable;
import io.reactivex.Single;
import io.reactivex.functions.Consumer;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.mail.MailAttachment;
import io.vertx.ext.mail.MailClient;
import io.vertx.ext.mail.MailConfig;
import io.vertx.ext.mail.MailMessage;

@Singleton
public class MailService {
	private static final Logger log = LoggerFactory.getLogger(MailService.class);
	private static final String PLACEHOLDER_FORMNAME = "[[FORMNAME]]";

	private final MeshRestClient adminClient;

	private final Vertx vertx;

	private final RenderService renderService;
	private final StatusService statusService;

	private final PluginEnvironment env;

	@Inject
	public MailService(
			@AdminClient MeshRestClient adminClient,
			Vertx vertx,
			FormsConfig configuration,
			PluginEnvironment env,
			RenderService renderService, StatusService statusService) {
		this.adminClient = adminClient;
		this.vertx = vertx;
		this.env = env;
		this.renderService = renderService;
		this.statusService = statusService;
	}

	/**
	 * Send admin and user mails for a submitted form. The language for label resolution is extracted
	 * from the {@code lang} query parameter of the given context.
	 *
	 * @param formtypeConfigs form type configs
	 * @param projectName  Mesh project name
	 * @param form         the submitted form
	 * @param formDataNode the saved form data node
	 * @param context      plugin context
	 */
	public void sendMails(FormtypeConfigsModel formtypeConfigs, String projectName, Form form, NodeResponse formDataNode, PluginContext context) {
		FormsConfig configuration = statusService.getEffectiveConfiguration(formtypeConfigs, form.getType());

		Single.zip(ParameterUtil.getFirstLanguage(context, env.options().getDefaultLanguage()), withBinaryItems(projectName, form, formDataNode), Pair::of).subscribe(languageAndData -> {
			String language = languageAndData.getLeft();
			// form data node with loaded binary items, so that file names can be rendered
			NodeResponse mailDataNode = languageAndData.getRight();
			boolean attachFileUploads = configuration.getMailOptions().isAttachFileUploads();
			// Check for admin mails in AdminMailElements.
			List<String> emails = form.getElementsInsideProperties()
				.filter(e -> e instanceof AdminMailElement)
				.map(e -> ((AdminMailElement) e).getSelectedEmails(formDataNode, language))
				.flatMap(List::stream)
				.collect(Collectors.toList());

			// Fallback to admin mail configured in the form itself.
			if (emails.isEmpty()) {
				String configuredAdminMail = StringUtils.trim(form.getEmail());

				emails = StringUtils.isBlank(configuredAdminMail)
					? Collections.emptyList()
					: Arrays.asList(StringUtils.split(configuredAdminMail, ','));
			}

			// send mail to admins
			if (!emails.isEmpty()) {
				String mailSourceFromForm = Optional.ofNullable(form.getMailsource()).map(map -> map.get(language)).orElse(null);
				TemplateWrapper template = TemplateWrapper.wrap(mailSourceFromForm, form.getMailtemp(), configuration.getAdminMailTemplate());

				if (template.isValid()) {
					String subject = StringUtils.firstNonBlank(
							Optional.ofNullable(form.getMailsubject()).map(map -> map.get(language)).orElse(null),
							configuration.getAdminMailSubject());

					subject = StringUtils.defaultIfBlank(subject, PLACEHOLDER_FORMNAME)
						.replace(PLACEHOLDER_FORMNAME, form.getName());

					sendMail(configuration, projectName, form, mailDataNode, context, subject, template, emails, attachFileUploads, language);
				} else {
					log.error(
							"Could not send admin mail for form {}, because no template configuration was found (template must be either configured in config.yml as \"adminMailTemplate\" or set in the form as \"mailtemp\").",
							form.getName());
				}
			}

			form.getElementsInsideProperties().filter(e -> e instanceof UsermailElement).map(e -> (UsermailElement) e).forEach(element -> {
				StringFieldImpl field = formDataNode.getFields().getStringField(element.getName());
				if (field == null) {
					return;
				}
				String userEmail = field.getString();
				if (StringUtils.isBlank(userEmail)) {
					return;
				}

				TemplateWrapper template = TemplateWrapper.wrap(element.getMailsource(language), element.getTemplate(), configuration.getUserMailTemplate());

				if (!template.isValid()) {
					log.error(
							"Could not send user mail for element {} in form {}, because no template configuration was found (template must be either configured in config.yml as \"userMailTemplate\" or set in the element as \"mailtemplate\").",
							element.getLabel(language, form.getUiSchema()), form.getName());
					return;
				}
				String subject = StringUtils.defaultIfBlank(element.getSubject(language), configuration.getUserMailSubject());

				subject = StringUtils.defaultIfBlank(subject, PLACEHOLDER_FORMNAME)
					.replace(PLACEHOLDER_FORMNAME, form.getName());

				sendMail(configuration, projectName, form, mailDataNode, context, subject, template, Collections.singletonList(userEmail), attachFileUploads, language);
			});
		}, error -> log.error("Error extracting language for mail sending", error));
	}

	/**
	 * Send a mail asynchronously. Option labels in the rendered template are resolved using
	 * the given language.
	 *
	 * @param configuration configuration
	 * @param projectName  the Mesh project name
	 * @param form         the form
	 * @param formDataNode the form data node
	 * @param context      the plugin context
	 * @param subject      the mail subject
	 * @param template     the mail template
	 * @param to           recipient address(es)
	 * @param attachFiles  whether to attach binary form fields as file attachments
	 * @param language     BCP-47 language tag for label resolution, may be {@code null}
	 */
	private void sendMail(FormsConfig configuration, String projectName, Form form, NodeResponse formDataNode, PluginContext context, String subject, TemplateWrapper template, List<String> to,
			boolean attachFiles, String language) {
		String from = configuration.getFromAddress();
		if (StringUtils.isBlank(from)) {
			log.warn("Sending mail will probably fail, because no \"fromAddress\" is configured in config.yml.");
		}

		context.put("baseUrl", FormDataService.getDownloadBaseUrl(form, projectName));
		context.put("form", new JsonObject(form.removeInactiveElements().toJson()));
		context.put("data", form.getReportableFormData(formDataNode, e -> e.isActive(), language));
		context.put("dataUuid", formDataNode.getUuid());

		renderService.render(context.data(), template, res -> {
			if (res.succeeded()) {
				MailMessage message = new MailMessage().setTo(to).setFrom(from).setSubject(subject).setHtml(res.result().toString());

				Consumer<MailMessage> send = m -> {
					MailClient client = MailClient.createShared(vertx, convertConfig(configuration.getMailOptions()), "client");
					client.sendMail(m).andThen(sendRes -> {
						if (sendRes.succeeded()) {
							log.debug("Main sent: " + sendRes.result().toString());
						} else {
							log.error("Error while sending mail", sendRes.cause());
						}
					});
				};
				if (attachFiles) {
					addAttachments(projectName, form, formDataNode, message).subscribe(send);
				} else {
					Single.just(message).subscribe(send);
				}
			} else {
				log.error("Error while rendering mail body", res.cause());
			}
		});
	}

	/**
	 * Transform the options to Vert.x configuration.
	 *
	 * @param mailOptions The plugin mail options.
	 * @return Vert.x mail configuration.
	 */
	private MailConfig convertConfig(MailOptions mailOptions) {
		MailConfig config = new MailConfig();
		config.setHostname(mailOptions.getHostname());
		config.setPort(mailOptions.getPort());
		config.setAuthMethods(mailOptions.getAuthMethods());
		config.setUsername(mailOptions.getUsername());
		config.setPassword(mailOptions.getPassword());
		config.setSsl(mailOptions.isSsl());
		config.setTrustAll(mailOptions.isTrustAll());
		config.setStarttls(mailOptions.getStartTls());
		config.setOwnHostname(mailOptions.getOwnHostname());
		config.setMaxPoolSize(mailOptions.getMaxPoolSize());
		config.setKeepAlive(mailOptions.isKeepAlive());
		return config;
	}

	/**
	 * Add files from binary fields as attachments to message
	 *
	 * @param projectName project name
	 * @param form
	 *            form
	 * @param formDataNode
	 *            form data
	 * @param message
	 *            message
	 * @return single message
	 */
	private Single<MailMessage> addAttachments(String projectName, Form form, NodeResponse formDataNode, MailMessage message) {
		List<String> fileItemUuids = getBinaryItemUuids(form, formDataNode);

		if (fileItemUuids.isEmpty()) {
			return Single.just(message);
		}

		// prepare attachments
		message.setAttachment(new ArrayList<>());

		// download all binary data and add as attachments
		return Observable.fromIterable(fileItemUuids).flatMapSingle(uuid -> {
			return adminClient.downloadBinaryField(projectName, uuid, formDataNode.getLanguage(), "binary").toSingle();
		}).flatMapSingle(download -> RxUtil.readEntireData(download.getFlowable())
		.map(buffer -> {
			message.getAttachment()
				.add(MailAttachment.create().setName(download.getFilename()).setContentType(download.getContentType()).setData(buffer));
			return message;
		})).lastOrError();
	}

	/**
	 * Get the UUIDs of the binary item nodes referenced by the binary elements of the form
	 *
	 * @param form form
	 * @param formDataNode form data
	 * @return list of binary item node UUIDs
	 */
	private List<String> getBinaryItemUuids(Form form, NodeResponse formDataNode) {
		return form.getElementsInsideProperties()
			.filter(element -> element instanceof BinaryElement)
			.flatMap(element -> {
				if (element.isList()) {
					NodeFieldList nodeFieldList = formDataNode.getFields().getNodeFieldList(element.getName());
					if (nodeFieldList != null) {
						List<NodeFieldListItem> items = Optional.ofNullable(nodeFieldList.getItems()).orElse(List.of());
						return items.stream().map(NodeFieldListItem::getUuid);
					}
				} else {
					NodeField nodeField = formDataNode.getFields().getNodeField(element.getName());
					if (nodeField != null) {
						return Stream.of(nodeField.getUuid());
					}
				}
				return Stream.empty();
			})
			.filter(uuid -> uuid != null)
			.collect(Collectors.toList());
	}

	/**
	 * Get a copy of the form data node, where the node fields of binary elements contain the loaded binary item nodes
	 * (which contain the file names). If loading the binary item nodes fails, the given form data node is returned.
	 *
	 * @param projectName project name
	 * @param form form
	 * @param formDataNode form data
	 * @return single form data node
	 */
	private Single<NodeResponse> withBinaryItems(String projectName, Form form, NodeResponse formDataNode) {
		List<String> fileItemUuids = getBinaryItemUuids(form, formDataNode);

		if (fileItemUuids.isEmpty()) {
			return Single.just(formDataNode);
		}

		NodeParameters nodeParams = new NodeParametersImpl().setLanguages(formDataNode.getLanguage());

		return Observable.fromIterable(fileItemUuids)
			.concatMapSingle(uuid -> adminClient.findNodeByUuid(projectName, uuid, nodeParams).toSingle())
			.toMap(NodeResponse::getUuid)
			.map(itemNodes -> {
				// copy the form data node, because the given instance is still used by the caller
				NodeResponse copy = JsonUtil.readValue(formDataNode.toJson(), NodeResponse.class);

				form.getElementsInsideProperties().filter(element -> element instanceof BinaryElement).forEach(element -> {
					if (element.isList()) {
						NodeFieldList nodeFieldList = copy.getFields().getNodeFieldList(element.getName());
						if (nodeFieldList != null && nodeFieldList.getItems() != null) {
							List<NodeFieldListItem> items = nodeFieldList.getItems().stream()
								.map(item -> itemNodes.containsKey(item.getUuid()) ? itemNodes.get(item.getUuid()) : item)
								.collect(Collectors.toList());
							copy.getFields().put(element.getName(), new NodeFieldListImpl().setItems(items));
						}
					} else {
						NodeField nodeField = copy.getFields().getNodeField(element.getName());
						if (nodeField != null && itemNodes.containsKey(nodeField.getUuid())) {
							copy.getFields().put(element.getName(), itemNodes.get(nodeField.getUuid()));
						}
					}
				});
				return copy;
			})
			.onErrorReturn(e -> {
				log.error("Error while loading binary items of form data {}", formDataNode.getUuid(), e);
				return formDataNode;
			});
	}
}
