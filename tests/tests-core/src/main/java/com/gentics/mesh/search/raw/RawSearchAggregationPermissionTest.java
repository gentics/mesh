package com.gentics.mesh.search.raw;

import static com.gentics.mesh.test.ClientHelper.call;
import static com.gentics.mesh.test.ElasticsearchTestMode.CONTAINER_ES6;
import static com.gentics.mesh.test.TestSize.PROJECT_AND_NODE;
import static io.netty.handler.codec.http.HttpResponseStatus.BAD_REQUEST;
import static io.netty.handler.codec.http.HttpResponseStatus.FORBIDDEN;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.apache.commons.lang3.RandomStringUtils;
import org.junit.Test;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gentics.mesh.FieldUtil;
import com.gentics.mesh.core.db.Tx;
import com.gentics.mesh.core.rest.node.NodeCreateRequest;
import com.gentics.mesh.core.rest.node.NodeResponse;
import com.gentics.mesh.core.rest.project.ProjectResponse;
import com.gentics.mesh.core.rest.schema.impl.SchemaReferenceImpl;
import com.gentics.mesh.core.rest.user.UserCreateRequest;
import com.gentics.mesh.core.rest.user.UserResponse;
import com.gentics.mesh.parameter.VersioningParameters;
import com.gentics.mesh.parameter.impl.VersioningParametersImpl;
import com.gentics.mesh.rest.client.MeshRestClientMessageException;
import com.gentics.mesh.test.MeshTestSetting;
import com.gentics.mesh.test.context.AbstractMeshTest;
import com.gentics.mesh.test.context.ClientHandler;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * SUP-20499: The raw search endpoints add the role permission filter only to the "query" member of the request. Aggregations which are evaluated
 * outside of the query context (e.g. the "global" aggregation) must still not expose documents the caller is not allowed to read.
 *
 * <p>
 * The anonymous requests deliberately return an empty hit list, so asserting on the hit count is not sufficient. Every test therefore asserts that
 * the marker values of the restricted elements appear nowhere in the response. Rejecting such a request with a 4xx status is also accepted as
 * secure behaviour. A positive control (same aggregation without "global", executed as admin) proves that the marker is indexed and that the
 * request is valid, so that a rejected anonymous request cannot pass for the wrong reason.
 */
@MeshTestSetting(elasticsearch = CONTAINER_ES6, testSize = PROJECT_AND_NODE, startServer = true)
public class RawSearchAggregationPermissionTest extends AbstractMeshTest {

	private static final String MATCH_ALL = "{\"size\":5,\"query\":{\"match_all\":{}}}";

	private static final String SUGGEST = "{\"suggest\":{\"s\":{\"text\":\"a\",\"term\":{\"field\":\"uuid\"}}}}";

	private static final String SIGNIFICANT_TERMS = "{\"size\":0,\"aggs\":{\"t\":{\"terms\":{\"field\":\"uuid\"},"
		+ "\"aggs\":{\"s\":{\"significant_terms\":{\"field\":\"uuid\"}}}}}}";

	private static final String MIN_DOC_COUNT_ZERO = "{\"size\":0,\"aggs\":{\"t\":{\"terms\":{\"field\":\"uuid\",\"min_doc_count\":0}}}}";

	/**
	 * Global aggregation with a top_hits sub aggregation.
	 */
	private static String globalTopHits(int size) {
		return "{\"size\":0,\"query\":{\"match_all\":{}},"
			+ "\"aggs\":{\"g\":{\"global\":{},\"aggs\":{\"d\":{\"top_hits\":{\"size\":" + size + "}}}}}}";
	}

	/**
	 * Positive control: same top_hits aggregation, but constrained by the query.
	 */
	private static String scopedTopHits(int size) {
		return "{\"size\":0,\"query\":{\"match_all\":{}},"
			+ "\"aggs\":{\"d\":{\"top_hits\":{\"size\":" + size + "}}}}";
	}

	/**
	 * Unpublished node in a project without anonymous permissions must not be exposed via /api/v2/rawSearch/nodes (draft).
	 */
	@Test
	public void testGlobalAggregationDoesNotExposeDraftNodes() {
		ProjectResponse project = createProject(randomName("restricted"));
		String nameMarker = randomName("unpublished-marker");
		NodeResponse node = createFolder(project, nameMarker);
		waitForSearchIdleEvent();

		assertLeakMarkersPresent(adminCall(() -> client().searchNodesRaw(scopedTopHits(100))), node.getUuid(), nameMarker);

		client().logout().blockingGet();

		// Controls: permission model intact for REST and the query part of the raw search
		call(() -> client().findNodeByUuid(project.getName(), node.getUuid(), new VersioningParametersImpl().draft()), FORBIDDEN);
		assertNoLeak("plain raw search", () -> client().searchNodesRaw(MATCH_ALL), node.getUuid(), nameMarker);

		assertNoLeak("global aggregation (draft)", () -> client().searchNodesRaw(globalTopHits(100)), node.getUuid(), nameMarker);
	}

	/**
	 * Published node in a project without anonymous permissions must not be exposed via /api/v2/rawSearch/nodes?version=published.
	 */
	@Test
	public void testGlobalAggregationDoesNotExposePublishedNodes() {
		ProjectResponse project = createProject(randomName("restricted"));
		String nameMarker = randomName("published-marker");
		NodeResponse node = createFolder(project, nameMarker);
		call(() -> client().publishNode(project.getName(), project.getRootNode().getUuid()));
		call(() -> client().publishNode(project.getName(), node.getUuid()));
		waitForSearchIdleEvent();

		VersioningParameters published = new VersioningParametersImpl().published();
		assertLeakMarkersPresent(adminCall(() -> client().searchNodesRaw(scopedTopHits(100), published)), node.getUuid(), nameMarker);

		client().logout().blockingGet();

		call(() -> client().findNodeByUuid(project.getName(), node.getUuid(), published), FORBIDDEN);
		assertNoLeak("plain raw search (published)", () -> client().searchNodesRaw(MATCH_ALL, published), node.getUuid(), nameMarker);

		assertNoLeak("global aggregation (published)", () -> client().searchNodesRaw(globalTopHits(100), published), node.getUuid(),
			nameMarker);
	}

	/**
	 * Unpublished node must not be exposed via the project scoped endpoint /api/v2/{project}/rawSearch/nodes.
	 */
	@Test
	public void testGlobalAggregationDoesNotExposeNodesViaProjectEndpoint() {
		ProjectResponse project = createProject(randomName("restricted"));
		String nameMarker = randomName("unpublished-marker");
		NodeResponse node = createFolder(project, nameMarker);
		waitForSearchIdleEvent();

		assertLeakMarkersPresent(adminCall(() -> client().searchNodesRaw(project.getName(), scopedTopHits(100))), node.getUuid(), nameMarker);

		client().logout().blockingGet();

		call(() -> client().findNodeByUuid(project.getName(), node.getUuid(), new VersioningParametersImpl().draft()), FORBIDDEN);
		assertNoLeak("plain project raw search", () -> client().searchNodesRaw(project.getName(), MATCH_ALL), node.getUuid(), nameMarker);

		assertNoLeak("global aggregation (project endpoint)", () -> client().searchNodesRaw(project.getName(), globalTopHits(100)),
			node.getUuid(), nameMarker);
	}

	/**
	 * A terms aggregation with a per-bucket top_hits sub aggregation must not be usable for bulk extraction of restricted nodes.
	 */
	@Test
	public void testGlobalTermsAggregationDoesNotExposeNodesInBulk() {
		ProjectResponse project = createProject(randomName("restricted"));
		List<String> markers = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			markers.add(createFolder(project, randomName("bulk-marker")).getUuid());
		}
		waitForSearchIdleEvent();

		String scopedTerms = "{\"size\":0,\"query\":{\"match_all\":{}},"
			+ "\"aggs\":{\"u\":{\"terms\":{\"field\":\"uuid\",\"size\":1000},\"aggs\":{\"d\":{\"top_hits\":{\"size\":1}}}}}}";
		String globalTerms = "{\"size\":0,\"query\":{\"match_all\":{}},"
			+ "\"aggs\":{\"g\":{\"global\":{},\"aggs\":{\"u\":{\"terms\":{\"field\":\"uuid\",\"size\":1000},"
			+ "\"aggs\":{\"d\":{\"top_hits\":{\"size\":1}}}}}}}}";
		String[] markerArray = markers.toArray(new String[0]);

		assertLeakMarkersPresent(adminCall(() -> client().searchNodesRaw(scopedTerms)), markerArray);

		client().logout().blockingGet();

		assertNoLeak("global terms aggregation", () -> client().searchNodesRaw(globalTerms), markerArray);
	}

	/**
	 * The user directory must not be exposed via /api/v2/rawSearch/users.
	 */
	@Test
	public void testGlobalAggregationDoesNotExposeUsers() {
		String username = randomName("sup20499user");
		String email = username + "@example.invalid";
		UserCreateRequest request = new UserCreateRequest();
		request.setUsername(username);
		request.setPassword("test1234");
		request.setEmailAddress(email);
		request.setGroupUuid(groupUuid());
		UserResponse user = call(() -> client().createUser(request));
		waitForSearchIdleEvent();

		assertLeakMarkersPresent(adminCall(() -> client().searchUsersRaw(scopedTopHits(100))), user.getUuid(), username, email);

		client().logout().blockingGet();

		call(() -> client().findUserByUuid(user.getUuid()), FORBIDDEN);
		assertNoLeak("plain raw user search", () -> client().searchUsersRaw(MATCH_ALL), user.getUuid(), username, email);

		String globalUsers = "{\"size\":0,\"query\":{\"match_all\":{}},"
			+ "\"aggs\":{\"g\":{\"global\":{},\"aggs\":{\"d\":{\"top_hits\":{\"size\":100,"
			+ "\"_source\":{\"includes\":[\"uuid\",\"username\",\"emailaddress\",\"firstname\",\"lastname\",\"groups.name\"]}}}}}}}";
		assertNoLeak("global aggregation (users)", () -> client().searchUsersRaw(globalUsers), user.getUuid(), username, email);
	}

	/**
	 * Names of projects the caller cannot read must not be exposed via /api/v2/rawSearch/projects.
	 */
	@Test
	public void testGlobalAggregationDoesNotExposeProjects() {
		ProjectResponse project = createProject(randomName("restricted"));
		waitForSearchIdleEvent();

		assertLeakMarkersPresent(adminCall(() -> client().searchProjectsRaw(scopedTopHits(100))), project.getUuid(), project.getName());

		client().logout().blockingGet();

		call(() -> client().findProjectByUuid(project.getUuid()), FORBIDDEN);
		assertNoLeak("plain raw project search", () -> client().searchProjectsRaw(MATCH_ALL), project.getUuid(), project.getName());

		String globalProjects = "{\"size\":0,\"query\":{\"match_all\":{}},"
			+ "\"aggs\":{\"g\":{\"global\":{},\"aggs\":{\"d\":{\"top_hits\":{\"size\":100,"
			+ "\"_source\":{\"includes\":[\"name\",\"uuid\"]}}}}}}}";
		assertNoLeak("global aggregation (projects)", () -> client().searchProjectsRaw(globalProjects), project.getUuid(), project.getName());
	}

	/**
	 * An authenticated user without permissions must not see unpublished nodes via /api/v2/rawSearch/nodes.
	 */
	@Test
	public void testGlobalAggregationDoesNotExposeDraftNodesToAuthenticatedUser() {
		ProjectResponse project = createProject(randomName("restricted"));
		String nameMarker = randomName("unpublished-marker");
		NodeResponse node = createFolder(project, nameMarker);
		waitForSearchIdleEvent();

		assertLeakMarkersPresent(adminCall(() -> client().searchNodesRaw(scopedTopHits(100))), node.getUuid(), nameMarker);

		loginAsUnprivilegedUser();

		call(() -> client().findNodeByUuid(project.getName(), node.getUuid(), new VersioningParametersImpl().draft()), FORBIDDEN);
		assertNoLeak("plain raw search (authenticated)", () -> client().searchNodesRaw(MATCH_ALL), node.getUuid(), nameMarker);

		assertNoLeak("global aggregation (draft, authenticated)", () -> client().searchNodesRaw(globalTopHits(100)), node.getUuid(),
			nameMarker);
	}

	/**
	 * An authenticated user without permissions must not see unpublished nodes via /api/v2/{project}/rawSearch/nodes.
	 */
	@Test
	public void testGlobalAggregationDoesNotExposeNodesViaProjectEndpointToAuthenticatedUser() {
		ProjectResponse project = createProject(randomName("restricted"));
		String nameMarker = randomName("unpublished-marker");
		NodeResponse node = createFolder(project, nameMarker);
		waitForSearchIdleEvent();

		assertLeakMarkersPresent(adminCall(() -> client().searchNodesRaw(project.getName(), scopedTopHits(100))), node.getUuid(), nameMarker);

		loginAsUnprivilegedUser();

		call(() -> client().findNodeByUuid(project.getName(), node.getUuid(), new VersioningParametersImpl().draft()), FORBIDDEN);
		assertNoLeak("plain project raw search (authenticated)", () -> client().searchNodesRaw(project.getName(), MATCH_ALL), node.getUuid(),
			nameMarker);

		assertNoLeak("global aggregation (project endpoint, authenticated)",
			() -> client().searchNodesRaw(project.getName(), globalTopHits(100)), node.getUuid(), nameMarker);
	}

	/**
	 * An authenticated user without permissions must not see the user directory via /api/v2/rawSearch/users.
	 */
	@Test
	public void testGlobalAggregationDoesNotExposeUsersToAuthenticatedUser() {
		String username = randomName("sup20499user");
		String email = username + "@example.invalid";
		UserCreateRequest request = new UserCreateRequest();
		request.setUsername(username);
		request.setPassword("test1234");
		request.setEmailAddress(email);
		request.setGroupUuid(groupUuid());
		UserResponse user = call(() -> client().createUser(request));
		waitForSearchIdleEvent();

		assertLeakMarkersPresent(adminCall(() -> client().searchUsersRaw(scopedTopHits(100))), user.getUuid(), username, email);

		loginAsUnprivilegedUser();

		call(() -> client().findUserByUuid(user.getUuid()), FORBIDDEN);
		assertNoLeak("plain raw user search (authenticated)", () -> client().searchUsersRaw(MATCH_ALL), user.getUuid(), username, email);

		assertNoLeak("global aggregation (users, authenticated)", () -> client().searchUsersRaw(globalTopHits(100)), user.getUuid(), username,
			email);
	}

	/**
	 * An authenticated user without permissions must not see names of restricted projects via /api/v2/rawSearch/projects.
	 */
	@Test
	public void testGlobalAggregationDoesNotExposeProjectsToAuthenticatedUser() {
		ProjectResponse project = createProject(randomName("restricted"));
		waitForSearchIdleEvent();

		assertLeakMarkersPresent(adminCall(() -> client().searchProjectsRaw(scopedTopHits(100))), project.getUuid(), project.getName());

		loginAsUnprivilegedUser();

		call(() -> client().findProjectByUuid(project.getUuid()), FORBIDDEN);
		assertNoLeak("plain raw project search (authenticated)", () -> client().searchProjectsRaw(MATCH_ALL), project.getUuid(),
			project.getName());

		assertNoLeak("global aggregation (projects, authenticated)", () -> client().searchProjectsRaw(globalTopHits(100)), project.getUuid(),
			project.getName());
	}

	/**
	 * Authenticated non-admin users get a 400 for request elements which are evaluated independently of the query. Admins are not restricted.
	 */
	@Test
	public void testRawSearchRejectsQueryIndependentFeaturesForNonAdmin() {
		adminCall(() -> client().searchNodesRaw(SUGGEST));
		adminCall(() -> client().searchNodesRaw(globalTopHits(1)));
		adminCall(() -> client().searchNodesRaw(SIGNIFICANT_TERMS));
		adminCall(() -> client().searchNodesRaw(MIN_DOC_COUNT_ZERO));

		loginAsUnprivilegedUser();

		assertQueryIndependentFeaturesRejected();
	}

	/**
	 * Anonymous users may use raw search, but are restricted like all other non-admin users.
	 */
	@Test
	public void testRawSearchRejectsQueryIndependentFeaturesForAnonymous() {
		client().logout().blockingGet();

		call(() -> client().searchNodesRaw(scopedTopHits(1)));

		assertQueryIndependentFeaturesRejected();
	}

	private void assertQueryIndependentFeaturesRejected() {
		call(() -> client().searchNodesRaw(SUGGEST), BAD_REQUEST, "search_error_raw_element_not_allowed", "suggest");
		call(() -> client().searchNodesRaw(globalTopHits(1)), BAD_REQUEST, "search_error_raw_element_not_allowed", "aggs.g.global");
		call(() -> client().searchNodesRaw(SIGNIFICANT_TERMS), BAD_REQUEST, "search_error_raw_element_not_allowed",
			"aggs.t.aggs.s.significant_terms");
		call(() -> client().searchNodesRaw(MIN_DOC_COUNT_ZERO), BAD_REQUEST, "search_error_raw_element_not_allowed",
			"aggs.t.terms.min_doc_count");
	}

	/**
	 * Aggregations which are constrained by the query keep working for non-admin users.
	 */
	@Test
	public void testScopedAggregationStillAllowedForNonAdmin() throws Exception {
		try (Tx tx = tx()) {
			recreateIndices();
		}
		waitForSearchIdleEvent();

		JsonObject response = new JsonObject(nonAdminCall(() -> client().searchNodesRaw(scopedTopHits(10))).toString());
		JsonArray aggregatedHits = response.getJsonArray("responses").getJsonObject(0).getJsonObject("aggregations").getJsonObject("d")
			.getJsonObject("hits").getJsonArray("hits");
		assertThat(aggregatedHits).as("Documents readable by the non-admin user").isNotEmpty();
	}

	/**
	 * Create a user in a new group with a new role that has no permissions, and log in as that user.
	 */
	private void loginAsUnprivilegedUser() {
		String name = randomName("unprivileged");
		createUserGroupRole(name);
		client().setLogin(name + "User", "test1234").login().blockingGet();
	}

	private static String randomName(String prefix) {
		return prefix + RandomStringUtils.randomAlphanumeric(8).toLowerCase();
	}

	private NodeResponse createFolder(ProjectResponse project, String name) {
		NodeCreateRequest request = new NodeCreateRequest();
		request.setParentNodeUuid(project.getRootNode().getUuid());
		request.setSchema(new SchemaReferenceImpl().setName("folder"));
		request.setLanguage("en");
		request.getFields().put("name", FieldUtil.createStringField(name));
		request.getFields().put("slug", FieldUtil.createStringField(name));
		return call(() -> client().createNode(project.getName(), request));
	}

	/**
	 * Positive control: the markers are indexed and the request shape is valid.
	 */
	private static void assertLeakMarkersPresent(ObjectNode response, String... markers) {
		String body = response.toString();
		for (String marker : markers) {
			assertThat(body).as("Positive control: marker must be found by an admin search").contains(marker);
		}
	}

	/**
	 * Assert that the request either is rejected with a client error or that its response does not contain any of the markers.
	 */
	private static void assertNoLeak(String description, ClientHandler<ObjectNode> handler, String... markers) {
		String body;
		try {
			body = handler.handle().blockingGet().toString();
		} catch (RuntimeException e) {
			if (e.getCause() instanceof MeshRestClientMessageException error && error.getStatusCode() >= 400 && error.getStatusCode() < 500) {
				// Rejecting the request is secure behaviour
				return;
			}
			throw e;
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
		for (String marker : markers) {
			assertThat(body).as(description + ": response must not contain restricted value").doesNotContain(marker);
		}
	}
}
