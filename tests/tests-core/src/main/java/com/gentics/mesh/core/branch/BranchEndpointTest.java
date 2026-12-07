package com.gentics.mesh.core.branch;

import static com.gentics.mesh.MeshVersion.CURRENT_API_BASE_PATH;
import static com.gentics.mesh.assertj.MeshAssertions.assertThat;
import static com.gentics.mesh.core.data.perm.InternalPermission.CREATE_PERM;
import static com.gentics.mesh.core.data.perm.InternalPermission.DELETE_PERM;
import static com.gentics.mesh.core.data.perm.InternalPermission.READ_PERM;
import static com.gentics.mesh.core.data.perm.InternalPermission.UPDATE_PERM;
import static com.gentics.mesh.core.rest.MeshEvent.BRANCH_CREATED;
import static com.gentics.mesh.core.rest.MeshEvent.BRANCH_DELETED;
import static com.gentics.mesh.core.rest.MeshEvent.BRANCH_MIGRATION_FINISHED;
import static com.gentics.mesh.core.rest.MeshEvent.BRANCH_MIGRATION_START;
import static com.gentics.mesh.core.rest.MeshEvent.BRANCH_UPDATED;
import static com.gentics.mesh.core.rest.MeshEvent.MICROSCHEMA_BRANCH_ASSIGN;
import static com.gentics.mesh.core.rest.MeshEvent.NODE_UPDATED;
import static com.gentics.mesh.core.rest.MeshEvent.PROJECT_LATEST_BRANCH_UPDATED;
import static com.gentics.mesh.core.rest.MeshEvent.SCHEMA_BRANCH_ASSIGN;
import static com.gentics.mesh.core.rest.MeshEvent.SCHEMA_MIGRATION_FINISHED;
import static com.gentics.mesh.core.rest.MeshEvent.SCHEMA_MIGRATION_START;
import static com.gentics.mesh.core.rest.common.Permission.CREATE;
import static com.gentics.mesh.core.rest.common.Permission.DELETE;
import static com.gentics.mesh.core.rest.common.Permission.READ;
import static com.gentics.mesh.core.rest.common.Permission.UPDATE;
import static com.gentics.mesh.core.rest.job.JobStatus.COMPLETED;
import static com.gentics.mesh.test.ClientHelper.call;
import static com.gentics.mesh.test.ClientHelper.validateDeletion;
import static com.gentics.mesh.test.TestDataProvider.INITIAL_BRANCH_NAME;
import static com.gentics.mesh.test.TestDataProvider.PROJECT_NAME;
import static com.gentics.mesh.test.TestSize.FULL;
import static io.netty.handler.codec.http.HttpResponseStatus.BAD_REQUEST;
import static io.netty.handler.codec.http.HttpResponseStatus.CONFLICT;
import static io.netty.handler.codec.http.HttpResponseStatus.FORBIDDEN;
import static io.netty.handler.codec.http.HttpResponseStatus.INTERNAL_SERVER_ERROR;
import static io.netty.handler.codec.http.HttpResponseStatus.NOT_FOUND;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.apache.commons.lang3.tuple.Pair;
import org.junit.Ignore;
import org.junit.Test;

import com.gentics.mesh.context.InternalActionContext;
import com.gentics.mesh.core.data.branch.HibBranch;
import com.gentics.mesh.core.data.dao.BranchDao;
import com.gentics.mesh.core.data.dao.RoleDao;
import com.gentics.mesh.core.data.project.HibProject;
import com.gentics.mesh.core.db.Tx;
import com.gentics.mesh.core.rest.SortOrder;
import com.gentics.mesh.core.rest.branch.BranchCreateRequest;
import com.gentics.mesh.core.rest.branch.BranchListResponse;
import com.gentics.mesh.core.rest.branch.BranchReference;
import com.gentics.mesh.core.rest.branch.BranchResponse;
import com.gentics.mesh.core.rest.branch.BranchUpdateRequest;
import com.gentics.mesh.core.rest.branch.info.BranchInfoMicroschemaList;
import com.gentics.mesh.core.rest.branch.info.BranchInfoSchemaList;
import com.gentics.mesh.core.rest.branch.info.BranchMicroschemaInfo;
import com.gentics.mesh.core.rest.branch.info.BranchSchemaInfo;
import com.gentics.mesh.core.rest.common.ListResponse;
import com.gentics.mesh.core.rest.event.branch.BranchMeshEventModel;
import com.gentics.mesh.core.rest.event.branch.BranchMicroschemaAssignModel;
import com.gentics.mesh.core.rest.event.branch.BranchSchemaAssignEventModel;
import com.gentics.mesh.core.rest.event.impl.MeshElementEventModelImpl;
import com.gentics.mesh.core.rest.event.project.ProjectBranchEventModel;
import com.gentics.mesh.core.rest.job.JobListResponse;
import com.gentics.mesh.core.rest.job.JobResponse;
import com.gentics.mesh.core.rest.job.JobStatus;
import com.gentics.mesh.core.rest.microschema.impl.MicroschemaResponse;
import com.gentics.mesh.core.rest.node.NodeCreateRequest;
import com.gentics.mesh.core.rest.node.NodeResponse;
import com.gentics.mesh.core.rest.node.NodeUpdateRequest;
import com.gentics.mesh.core.rest.node.version.NodeVersionsResponse;
import com.gentics.mesh.core.rest.node.version.VersionInfo;
import com.gentics.mesh.core.rest.node.field.impl.StringFieldImpl;
import com.gentics.mesh.core.rest.project.ProjectCreateRequest;
import com.gentics.mesh.core.rest.project.ProjectReference;
import com.gentics.mesh.core.rest.tag.TagListResponse;
import com.gentics.mesh.core.rest.schema.MicroschemaReference;
import com.gentics.mesh.core.rest.schema.SchemaReference;
import com.gentics.mesh.core.rest.user.NodeReference;
import com.gentics.mesh.core.rest.schema.SchemaVersionModel;
import com.gentics.mesh.core.rest.schema.impl.MicroschemaReferenceImpl;
import com.gentics.mesh.core.rest.schema.impl.SchemaReferenceImpl;
import com.gentics.mesh.core.rest.schema.impl.SchemaResponse;
import com.gentics.mesh.core.rest.schema.impl.SchemaUpdateRequest;
import com.gentics.mesh.core.rest.schema.impl.StringFieldSchemaImpl;
import com.gentics.mesh.event.EventQueueBatch;
import com.gentics.mesh.parameter.LinkType;
import com.gentics.mesh.parameter.ParameterProvider;
import com.gentics.mesh.parameter.client.GenericParametersImpl;
import com.gentics.mesh.parameter.client.NodeParametersImpl;
import com.gentics.mesh.parameter.client.PagingParametersImpl;
import com.gentics.mesh.parameter.impl.RolePermissionParametersImpl;
import com.gentics.mesh.parameter.impl.SchemaUpdateParametersImpl;
import com.gentics.mesh.parameter.impl.SortingParametersImpl;
import com.gentics.mesh.parameter.impl.VersioningParametersImpl;
import com.gentics.mesh.rest.client.MeshRestClientMessageException;
import com.gentics.mesh.test.MeshTestSetting;
import com.gentics.mesh.test.context.AbstractMeshTest;
import com.gentics.mesh.test.definition.BasicRestTestcases;
import com.gentics.mesh.test.util.TestUtils;
import com.gentics.mesh.util.UUIDUtil;

import io.reactivex.Observable;

@MeshTestSetting(testSize = FULL, startServer = true)
public class BranchEndpointTest extends AbstractMeshTest implements BasicRestTestcases {

	@Override
	public void testUpdateMultithreaded() throws Exception {
		// TODO Auto-generated method stub
	}

	@Test
	@Override
	public void testReadByUuidMultithreaded() throws Exception {
		int nJobs = 200;
		try (Tx tx = tx()) {
			String projectName = PROJECT_NAME;
			String uuid = initialBranchUuid();

			Observable.range(0, nJobs)
				.flatMapCompletable(i -> client().findBranchByUuid(projectName, uuid).toCompletable())
				.blockingAwait();
		}
	}

	@Test
	@Override
	public void testDeleteByUUIDMultithreaded() throws Exception {
		String uuid = createBranchWithMigration("ToBeDeleted", false, null).getUuid();
		validateDeletion(i -> client().deleteBranch(PROJECT_NAME, uuid), 3);
		call(() -> client().findBranchByUuid(PROJECT_NAME, uuid), NOT_FOUND, "object_not_found_for_uuid", uuid);
	}

	@Test
	@Override
	@Ignore
	public void testCreateMultithreaded() throws Exception {
		String branchName = "Branch V";
		try (Tx tx = tx()) {
			HibProject project = project();
			int nJobs = 100;

			Set<BranchResponse> responseFutures = new HashSet<>();
			for (int i = 0; i < nJobs; i++) {
				BranchCreateRequest request = new BranchCreateRequest();
				request.setName(branchName + i);
				responseFutures.add(client().createBranch(PROJECT_NAME, request).blockingGet());
			}

			Set<String> uuids = new HashSet<>();
			uuids.add(initialBranchUuid());
			for (BranchResponse response : responseFutures) {
				assertThat(response).as("Response").isNotNull();
				assertThat(uuids).as("Existing uuids").doesNotContain(response.getUuid());
				uuids.add(response.getUuid());
			}

			// All branches must form a chain
			Set<String> foundBranches = new HashSet<>();
			HibBranch previousBranch = null;
			HibBranch branch = project.getInitialBranch();

			do {
				assertThat(branch).as("Branch").isNotNull().hasPrevious(previousBranch);
				assertThat(foundBranches).as("Existing uuids").doesNotContain(branch.getUuid());
				foundBranches.add(branch.getUuid());
				previousBranch = branch;
				branch = branch.getNextBranches().get(0);
			} while (branch != null);

			assertThat(previousBranch).as("Latest Branch").matches(project.getLatestBranch());
			assertThat(foundBranches).as("Found Branchs").containsOnlyElementsOf(uuids);
		}
	}

	@Test
	@Override
	public void testReadByUuidMultithreadedNonBlocking() throws Exception {
		int nJobs = 200;
		try (Tx tx = tx()) {
			Observable.range(1, nJobs)
				.flatMapCompletable(i -> client().findBranchByUuid(PROJECT_NAME, initialBranchUuid()).toCompletable())
				.blockingAwait();
		}
	}

	@Test
	@Override
	public void testCreate() throws Exception {
		String branchName = "Branch V1";

		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(branchName);

		expect(BRANCH_CREATED).match(1, MeshElementEventModelImpl.class, event -> {
			assertThat(event).hasName(branchName).uuidNotNull();
		});
		expect(BRANCH_MIGRATION_START).one();
		expect(BRANCH_MIGRATION_FINISHED).one();
		expect(NODE_UPDATED).total(58);

		waitForJobs(() -> {
			BranchResponse response = call(() -> client().createBranch(PROJECT_NAME, request));
			assertThat(response).as("Branch Response").isNotNull().hasName(branchName).isActive().isNotMigrated();
		}, COMPLETED, 1);

		awaitEvents();

		BranchListResponse branches = call(() -> client().findBranches(PROJECT_NAME));
		branches.getData().forEach(branch -> assertThat(branch).as("Branch " + branch.getName()).isMigrated());
	}

	@Test
	public void testCreateWithPrefix() throws Exception {
		String branchName = "Branch V1";

		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(branchName);
		request.setPathPrefix("/blub");

		waitForJobs(() -> {
			BranchResponse response = call(() -> client().createBranch(PROJECT_NAME, request));
			assertEquals("/blub", response.getPathPrefix());
			assertThat(response).as("Branch Response").isNotNull().hasName(branchName).isActive().isNotMigrated();
		}, COMPLETED, 1);

		BranchListResponse branches = call(() -> client().findBranches(PROJECT_NAME));
		branches.getData().forEach(branch -> assertThat(branch).as("Branch " + branch.getName()).isMigrated());
	}

	@Override
	public void testCreateWithNoPerm() throws Exception {
		String branchName = "Branch V1";
		try (Tx tx = tx()) {
			RoleDao roleDao = tx.roleDao();

			HibProject project = project();
			roleDao.grantPermissions(role(), project, READ_PERM);
			roleDao.revokePermissions(role(), project, UPDATE_PERM);
			tx.success();
		}
		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(branchName);
		call(() -> client().createBranch(PROJECT_NAME, request), FORBIDDEN, "error_missing_perm", projectUuid() + "/" + PROJECT_NAME,
			CREATE_PERM.getRestPerm().getName());
	}

	@Test
	@Override
	public void testCreateWithUuid() throws Exception {
		String branchName = "Branch V1";
		String uuid = UUIDUtil.randomUUID();

		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(branchName);

		waitForJobs(() -> {
			BranchResponse response = call(() -> client().createBranch(PROJECT_NAME, uuid, request));
			assertThat(response).as("Branch Response").isNotNull().hasName(branchName).isActive().isNotMigrated().hasUuid(uuid);
		}, COMPLETED, 1);

		BranchListResponse branchs = call(() -> client().findBranches(PROJECT_NAME, new PagingParametersImpl().setPerPage(Long.MAX_VALUE)));
		branchs.getData().forEach(branch -> assertThat(branch).as("Branch " + branch.getName()).isMigrated());
	}

	@Test
	@Override
	@Ignore("Not valid over dup UUIDs being allowed globally")
	public void testCreateWithDuplicateUuid() throws Exception {
		String branchName = "Branch V1";
		try (Tx tx = tx()) {
			HibProject project = project();
			String uuid = user().getUuid();

			BranchUpdateRequest request = new BranchUpdateRequest();
			request.setName(branchName);

			call(() -> client().updateBranch(project.getName(), uuid, request), INTERNAL_SERVER_ERROR, "error_internal");
		}
	}

	@Test
	public void testCreateWithoutName() throws Exception {
		call(() -> client().createBranch(PROJECT_NAME, new BranchCreateRequest()), BAD_REQUEST, "branch_missing_name");
	}

	@Test
	public void testCreateWithConflictingName1() throws Exception {
		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(PROJECT_NAME);
		call(() -> client().createBranch(PROJECT_NAME, request), CONFLICT, "branch_conflicting_name", PROJECT_NAME);
	}

	@Test
	public void testCreateWithConflictingName2() throws Exception {
		BranchCreateRequest request = new BranchCreateRequest();
		String branchName = "New Branch";
		request.setName(branchName);
		waitForJobs(() -> {
			call(() -> client().createBranch(PROJECT_NAME, request));
		}, COMPLETED, 1);
		call(() -> client().createBranch(PROJECT_NAME, request), CONFLICT, "branch_conflicting_name", branchName);
	}

	@Test
	public void testCreateWithConflictingName3() throws Exception {
		String branchName = "New Branch";
		String newProjectName = "otherproject";

		// 1. Create a new branch
		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(branchName);
		waitForJobs(() -> {
			call(() -> client().createBranch(PROJECT_NAME, request));
		}, COMPLETED, 1);

		// 2. Create a new project and branch and use the same name. This is allowed and should not raise any error.
		ProjectCreateRequest createProject = new ProjectCreateRequest();
		createProject.setName(newProjectName);
		createProject.setSchema(new SchemaReferenceImpl().setName("folder"));
		call(() -> client().createProject(createProject));
		waitForJobs(() -> {
			call(() -> client().createBranch(newProjectName, request));
		}, COMPLETED, 1);
	}

	@Test
	@Override
	public void testCreateReadDelete() throws Exception {
		BranchResponse created = createBranchWithMigration("ToBeDeleted", false, null);
		BranchResponse read = call(() -> client().findBranchByUuid(PROJECT_NAME, created.getUuid()));
		assertThat(read).as("Read branch").hasName("ToBeDeleted").hasUuid(created.getUuid());

		call(() -> client().deleteBranch(PROJECT_NAME, created.getUuid()));
		call(() -> client().findBranchByUuid(PROJECT_NAME, created.getUuid()), NOT_FOUND, "object_not_found_for_uuid", created.getUuid());
	}

	@Test
	public void testCreateWithHostname() {
		String branchName = "MyBranch";
		String hostname = "my.host";
		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(branchName);
		request.setHostname(hostname);
		request.setSsl(true);
		waitForJobs(() -> {
			BranchResponse response = call(() -> client().createBranch(PROJECT_NAME, request));
			assertThat(response).as("Created branch").hasName(branchName).hasHostname(hostname).hasSSL(true);
		}, COMPLETED, 1);
	}

	@Test
	public void testCreateWithSsl() {
		String branchName = "MyBranch";
		Boolean ssl = true;

		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(branchName);
		request.setSsl(ssl);

		waitForJobs(() -> {
			BranchResponse response = call(() -> client().createBranch(PROJECT_NAME, request));
			assertThat(response).as("Created branch").hasName(branchName).hasSsl(ssl);
		}, COMPLETED, 1);
	}

	@Test
	public void testCreateAsLatest() {
		BranchListResponse projectBranches = call(() -> client().findBranches(PROJECT_NAME));
		assertThat(projectBranches.getData().stream().filter(BranchResponse::getLatest).collect(Collectors.toList())).as("Latest branches")
			.hasSize(1);

		String branchName = "Latest";
		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(branchName);

		waitForJobs(() -> {
			BranchResponse response = call(() -> client().createBranch(PROJECT_NAME, request));
			assertThat(response).as("Created branch").hasName(branchName).isLatest();

			BranchListResponse updatedProjectBranches = call(() -> client().findBranches(PROJECT_NAME));
			assertThat(updatedProjectBranches.getData().stream().filter(BranchResponse::getLatest).collect(Collectors.toList()))
				.as("New latest branches")
				.usingElementComparatorIgnoringFields("creator", "editor", "permissions", "rolePerms").containsOnly(response);
		}, COMPLETED, 1);
	}

	@Test
	public void testCreateNotAsLatest() {
		BranchListResponse projectBranches = call(() -> client().findBranches(PROJECT_NAME));
		assertThat(projectBranches.getData().stream().filter(BranchResponse::getLatest).collect(Collectors.toList())).as("Latest branches")
			.hasSize(1);
		BranchResponse latestBranch = projectBranches.getData().stream().filter(BranchResponse::getLatest).findFirst().get();

		String branchName = "Not Latest";
		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(branchName);
		request.setLatest(false);

		waitForJobs(() -> {
			BranchResponse response = call(() -> client().createBranch(PROJECT_NAME, request));
			assertThat(response).as("Created branch").hasName(branchName).isNotLatest();

			BranchListResponse updatedProjectBranches = call(() -> client().findBranches(PROJECT_NAME));
			assertThat(updatedProjectBranches.getData().stream().filter(BranchResponse::getLatest).collect(Collectors.toList()))
				.as("New latest branches")
				.usingElementComparatorIgnoringFields("creator", "editor", "permissions", "rolePerms").containsOnly(latestBranch);
		}, COMPLETED, 1);
	}

	@Test
	public void testCreateMultipleNotAsLatest() {
		BranchListResponse projectBranches = call(() -> client().findBranches(PROJECT_NAME));
		assertThat(projectBranches.getData().stream().filter(BranchResponse::getLatest).collect(Collectors.toList())).as("Latest branches")
			.hasSize(1);
		BranchResponse latestBranch = projectBranches.getData().stream().filter(BranchResponse::getLatest).findFirst().get();

		for (String branchName : Arrays.asList("Branch 1", "Branch 2", "Branch 3")) {
			BranchCreateRequest request = new BranchCreateRequest();
			request.setName(branchName);
			request.setLatest(false);

			waitForJobs(() -> {
				BranchResponse response = call(() -> client().createBranch(PROJECT_NAME, request));
				assertThat(response).as("Created branch").hasName(branchName).isNotLatest();

				BranchListResponse updatedProjectBranches = call(() -> client().findBranches(PROJECT_NAME));
				assertThat(updatedProjectBranches.getData().stream().filter(BranchResponse::getLatest).collect(Collectors.toList()))
					.as("New latest branches")
					.usingElementComparatorIgnoringFields("creator", "editor", "permissions", "rolePerms").containsOnly(latestBranch);
			}, COMPLETED, 1);
		}
	}

	@Test
	public void testCreateWithoutBaseBranch() {
		HibBranch latest = createBranch("Latest", true);

		BranchCreateRequest request = new BranchCreateRequest();
		request.setName("New Branch");
		HibBranch created = createBranch(request);

		tx(() -> {
			assertThat(reloadBranch(created)).as("New Branch").isNotNull().hasPrevious(latest);
		});
	}

	@Test
	public void testCreateWithBaseBranchByUuid() {
		createBranch("Latest", true);
		HibBranch base = createBranch("Base", false);
		String baseUuid = tx(() -> base.getUuid());

		BranchCreateRequest request = new BranchCreateRequest();
		request.setName("New Branch");
		request.setBaseBranch(new BranchReference().setUuid(baseUuid));
		grantAdmin();
		HibBranch created = createBranch(request);

		tx(() -> {
			assertThat(reloadBranch(created)).as("New Branch").isNotNull().hasPrevious(base);
		});
	}

	@Test
	public void testCreateWithBaseBranchByName() {
		createBranch("Latest", true);
		HibBranch base = createBranch("Base", false);
		String baseName = tx(() -> base.getName());

		BranchCreateRequest request = new BranchCreateRequest();
		request.setName("New Branch");
		request.setBaseBranch(new BranchReference().setName(baseName));
		grantAdmin();
		HibBranch created = createBranch(request);

		tx(() -> {
			assertThat(reloadBranch(created)).as("New Branch").isNotNull().hasPrevious(base);
		});
	}

	@Test
	public void testCreateWithNoPermBaseBranch() {
		HibBranch latest = createBranch("Latest", true);
		String latestUuid = tx(() -> latest.getUuid());
		tx(tx -> {
			RoleDao roleDao = tx.roleDao();

			roleDao.revokePermissions(role(), latest, READ_PERM);
		});

		BranchCreateRequest request = new BranchCreateRequest();
		request.setName("New Branch");
		request.setBaseBranch(new BranchReference().setUuid(latestUuid));
		call(() -> client().createBranch(PROJECT_NAME, request), FORBIDDEN, "error_missing_perm", latestUuid, READ_PERM.getRestPerm().getName());
	}

	@Test
	public void testCreateWithBogusBaseBranch() {
		BranchCreateRequest request = new BranchCreateRequest();
		request.setName("New Branch");
		request.setBaseBranch(new BranchReference().setUuid("bogus"));
		call(() -> client().createBranch(PROJECT_NAME, request), NOT_FOUND, "object_not_found_for_uuid", "bogus");
	}

	@Test
	public void testCreateWithEmptyBaseBranchReference() {
		BranchCreateRequest request = new BranchCreateRequest();
		request.setName("New Branch");
		request.setBaseBranch(new BranchReference());

		createBranch(request);
	}

	@Test
	@Override
	public void testReadByUUID() throws Exception {

		List<Pair<String, String>> branchInfo = new ArrayList<>();
		EventQueueBatch batch = createBatch();

		try (Tx tx = tx()) {
			BranchDao branchDao = tx.branchDao();
			HibProject project = project();
			HibBranch initialBranch = project.getInitialBranch();
			branchInfo.add(Pair.of(initialBranch.getUuid(), initialBranch.getName()));

			HibBranch firstBranch = branchDao.create(project, "One", user(), batch);
			branchInfo.add(Pair.of(firstBranch.getUuid(), firstBranch.getName()));

			HibBranch secondBranch = branchDao.create(project, "Two", user(), batch);
			branchInfo.add(Pair.of(secondBranch.getUuid(), secondBranch.getName()));

			HibBranch thirdBranch = branchDao.create(project, "Three", user(), batch);
			branchInfo.add(Pair.of(thirdBranch.getUuid(), thirdBranch.getName()));

			tx.success();
		}

		for (Pair<String, String> info : branchInfo) {
			BranchResponse response = call(() -> client().findBranchByUuid(PROJECT_NAME, info.getKey()));
			assertThat(response).isNotNull().hasName(info.getValue()).hasUuid(info.getKey()).isActive().hasPathPrefix("");
		}

	}

	@Test
	@Override
	public void testPermissionResponse() {
		BranchResponse branch = client().findBranches(PROJECT_NAME).blockingGet().getData().get(0);
		assertThat(branch.getPermissions()).hasNoPublishPermsSet();
	}

	@Test
	public void testReadByBogusUUID() throws Exception {
		String bogusUuid = UUIDUtil.randomUUID();
		call(() -> client().findBranchByUuid(PROJECT_NAME, bogusUuid), NOT_FOUND, "object_not_found_for_uuid", bogusUuid);
	}

	@Test
	@Override
	public void testReadByUuidWithRolePerms() {
		String roleUuid = db().tx(() -> role().getUuid());
		BranchResponse response = call(() -> client().findBranchByUuid(PROJECT_NAME, initialBranchUuid(), new RolePermissionParametersImpl()
			.setRoleUuid(roleUuid)));
		assertThat(response.getRolePerms()).hasPerm(READ, CREATE, UPDATE, DELETE);
	}

	@Test
	@Override
	public void testReadByUUIDWithMissingPermission() throws Exception {
		revokeAdmin();
		try (Tx tx = tx()) {
			RoleDao roleDao = tx.roleDao();
			roleDao.revokePermissions(role(), project().getInitialBranch(), READ_PERM);
			tx.success();
		}
		call(() -> client().findBranchByUuid(PROJECT_NAME, initialBranchUuid()), FORBIDDEN, "error_missing_perm", initialBranchUuid(),
			READ_PERM.getRestPerm().getName());
	}

	@Test
	@Override
	public void testReadMultiple() throws Exception {
		EventQueueBatch batch = createBatch();
		HibBranch initialBranch;
		HibBranch firstBranch;
		HibBranch thirdBranch;
		HibBranch secondBranch;

		try (Tx tx = tx()) {
			BranchDao branchDao = tx.branchDao();
			HibProject project = project();
			initialBranch = project.getInitialBranch();
			firstBranch = branchDao.create(project, "One", user(), batch);
			secondBranch = branchDao.create(project, "Two", user(), batch);
			thirdBranch = branchDao.create(project, "Three", user(), batch);
			tx.success();
		}

		try (Tx tx = tx()) {
			ListResponse<BranchResponse> responseList = call(() -> client().findBranches(PROJECT_NAME));
			InternalActionContext ac = mockActionContext();
			BranchDao branchDao = tx.branchDao();
			BranchResponse initial = branchDao.transformToRestSync(reloadBranch(initialBranch), ac, 0);
			BranchResponse second = branchDao.transformToRestSync(reloadBranch(secondBranch),ac, 0);
			BranchResponse first = branchDao.transformToRestSync(reloadBranch(firstBranch), ac, 0);
			BranchResponse third = branchDao.transformToRestSync(reloadBranch(thirdBranch), ac, 0);
			assertThat(responseList).isNotNull();
			assertThat(responseList.getData()).usingElementComparatorOnFields("uuid", "name").containsOnly(initial,
				first, second, third);
		}

		verifySorting(param -> call(() -> client().findBranches(PROJECT_NAME, param)), BranchResponse::getName, "name", "List of branch names");
	}

	@Test
	@Override
	public void testReadPermittedSorted() throws Exception {
		for (int i = 0; i < 10; i++) {
			final String name = "test12345_" + i;
			boolean even = (i % 2) == 0;
			waitForJobs(() -> {
				BranchCreateRequest request = new BranchCreateRequest();
				request.setName(name);
				BranchResponse response = call(() -> client().createBranch(PROJECT_NAME, request));
				if (even) {
					tx(tx -> {
						tx.roleDao().revokePermissions(role(), tx.branchDao().findByUuid(project(), response.getUuid()), READ_PERM);
					});
				}
			}, COMPLETED, 1);
		}
		BranchListResponse list = call(() -> client().findBranches(PROJECT_NAME, new SortingParametersImpl("name", SortOrder.DESCENDING)));
		assertEquals("Total data size should be 6", 6, list.getData().size());
		assertThat(list.getData()).isSortedAccordingTo((fa, fb) -> getTestContext().getSortComparator().reversed().compare(
				fa != null ? fa.getName() : null,
				fb != null ? fb.getName() : null));
	}


	@Test
	@Override
	public void testReadPermittedSortedWrongField() throws Exception {
		MeshRestClientMessageException error = call(() -> client().findBranches(PROJECT_NAME, new SortingParametersImpl("existiertleidernicht", SortOrder.DESCENDING)), BAD_REQUEST);
		assertThat(error.getResponseMessage().getMessage()).as("Error message").startsWith("The following column names are not allowed for sorting: [existiertleidernicht].");
	}

	@Test
	public void testReadMultipleWithRestrictedPermissions() throws Exception {
		EventQueueBatch batch = createBatch();
		HibBranch initialBranch = tx(() -> initialBranch());

		HibBranch firstBranch;
		HibBranch secondBranch;
		HibBranch thirdBranch;

		try (Tx tx = tx()) {
			BranchDao branchDao = tx.branchDao();
			HibProject project = tx.projectDao().findByUuid(projectUuid());
			firstBranch = branchDao.create(project, "One", user(), batch);
			secondBranch = branchDao.create(project, "Two", user(), batch);
			thirdBranch = branchDao.create(project, "Three", user(), batch);
			tx.success();
		}
		revokeAdmin();
		try (Tx tx = tx()) {
			RoleDao roleDao = tx.roleDao();
			roleDao.revokePermissions(role(), firstBranch, READ_PERM);
			roleDao.revokePermissions(role(), thirdBranch, READ_PERM);
			tx.success();
		}

		ListResponse<BranchResponse> responseList = call(() -> client().findBranches(PROJECT_NAME));

		try (Tx tx = tx()) {
			InternalActionContext ac = mockActionContext();
			assertThat(responseList).isNotNull();
			BranchDao branchDao = tx.branchDao();
			BranchResponse initial = branchDao.transformToRestSync(reloadBranch(initialBranch), ac, 0);
			BranchResponse second = branchDao.transformToRestSync(reloadBranch(secondBranch),ac, 0);
			assertThat(responseList.getData()).usingElementComparatorOnFields("uuid", "name").containsOnly(initial, second);
		}
	}

	@Test
	@Override
	public void testUpdate() throws Exception {
		String newName = "New Branch Name";
		String anotherNewName = "Another New Branch Name";

		expect(BRANCH_UPDATED).match(1, MeshElementEventModelImpl.class, event -> {
			assertThat(event).hasName(newName).hasUuid(initialBranchUuid());
		});

		// change name
		BranchUpdateRequest request1 = new BranchUpdateRequest();
		request1.setName(newName);
		BranchResponse response = call(() -> client().updateBranch(PROJECT_NAME, initialBranchUuid(), request1));
		assertThat(response).as("Updated Branch").isNotNull().hasName(newName).isActive();

		awaitEvents();

		// change active
		BranchUpdateRequest request2 = new BranchUpdateRequest();
		// request2.setActive(false);
		response = call(() -> client().updateBranch(PROJECT_NAME, initialBranchUuid(), request2));
		assertThat(response).as("Updated Branch").isNotNull().hasName(newName).isInactive();

		// change active and name
		BranchUpdateRequest request3 = new BranchUpdateRequest();
		// request3.setActive(true);
		request3.setName(anotherNewName);
		response = call(() -> client().updateBranch(PROJECT_NAME, initialBranchUuid(), request3));
		assertThat(response).as("Updated Branch").isNotNull().hasName(anotherNewName).isActive();
	}

	@Test
	public void testUpdateWithNameConflict() throws Exception {
		EventQueueBatch batch = createBatch();
		String newName = "New Branch Name";
		try (Tx tx = tx()) {
			BranchDao branchDao = tx.branchDao();
			branchDao.create(project(), newName, user(), batch);
			tx.success();
		}
		BranchUpdateRequest request = new BranchUpdateRequest();
		request.setName(newName);
		call(() -> client().updateBranch(PROJECT_NAME, initialBranchUuid(), request), CONFLICT, "branch_conflicting_name", newName);

	}

	@Test
	@Override
	public void testUpdateByUUIDWithoutPerm() throws Exception {
		revokeAdmin();
		try (Tx tx = tx()) {
			RoleDao roleDao = tx.roleDao();
			roleDao.revokePermissions(role(), project().getInitialBranch(), UPDATE_PERM);
			tx.success();
		}
		BranchUpdateRequest request = new BranchUpdateRequest();
		// request.setActive(false);
		call(() -> client().updateBranch(PROJECT_NAME, initialBranchUuid(), request), FORBIDDEN, "error_missing_perm", initialBranchUuid(),
			UPDATE_PERM.getRestPerm().getName());
	}

	@Test
	public void testUpdateHostname() {
		String hostname = "new.hostname";

		BranchUpdateRequest request = new BranchUpdateRequest();
		request.setHostname(hostname);
		BranchResponse response = call(() -> client().updateBranch(PROJECT_NAME, initialBranchUuid(), request));
		assertThat(response).as("Updated branch").hasHostname(hostname);
	}

	@Test
	public void testUpdateHostname2() {
		String hostname = "new.hostname";

		BranchUpdateRequest request = new BranchUpdateRequest();
		request.setHostname(hostname);
		request.setName(INITIAL_BRANCH_NAME);
		BranchResponse response = call(() -> client().updateBranch(PROJECT_NAME, initialBranchUuid(), request));
		assertThat(response).as("Updated branch").hasHostname(hostname);
	}

	@Test
	public void testUpdatePathPrefix() {

		testPrefix("my/prefix");
		testPrefix("");
		testPrefix("test");
		testPrefix("/test");

	}

	private void testPrefix(String prefix) {
		BranchUpdateRequest request = new BranchUpdateRequest();
		request.setPathPrefix(prefix);
		request.setName(INITIAL_BRANCH_NAME);
		BranchResponse response = call(() -> client().updateBranch(PROJECT_NAME, initialBranchUuid(), request));
		assertThat(response).as("Updated branch").hasPathPrefix(prefix);

		BranchResponse response1 = call(() -> client().findBranchByUuid(PROJECT_NAME, response.getUuid()));
		assertThat(response1).as("Read updated branch").hasPathPrefix(prefix);

		// Ensure that the paths in the response are also prefixed
		checkPathRendering(CURRENT_API_BASE_PATH + "/dummy/webroot", prefix, LinkType.FULL);
		checkPathRendering("", prefix, LinkType.SHORT);

	}

	private void checkPathRendering(String basePath, String prefix, LinkType type) {
		NodeResponse nodeResponse = call(
			() -> client().findNodeByUuid(PROJECT_NAME, contentUuid(), new NodeParametersImpl().setResolveLinks(type)));

		String segment = prefix;
		if (!prefix.isEmpty() && !prefix.startsWith("/")) {
			segment = "/" + prefix;
		}
		assertEquals(basePath + segment + "/News/News%20Overview.en.html", nodeResponse.getPath());
		assertEquals(basePath + segment + "/Neuigkeiten/News%20Overview.de.html", nodeResponse.getLanguagePaths().get("de"));
		assertEquals(basePath + segment + "/News/News%20Overview.en.html", nodeResponse.getLanguagePaths().get("en"));
	}

	@Test
	public void testUpdateSsl() {
		Boolean ssl = true;

		BranchUpdateRequest request = new BranchUpdateRequest();
		request.setSsl(ssl);
		BranchResponse response = call(() -> client().updateBranch(PROJECT_NAME, initialBranchUuid(), request));
		assertThat(response).as("Updated branch").hasSsl(ssl);
	}

	@Test
	public void testSetLatest() {
		Map<String, String> branchMap = new HashMap<>();
		for (String branchName : Arrays.asList("Branch 1", "Branch 2", "Branch 3")) {
			BranchCreateRequest request = new BranchCreateRequest();
			request.setName(branchName);
			request.setLatest(false);

			waitForJobs(() -> {
				BranchResponse response = call(() -> client().createBranch(PROJECT_NAME, request));
				assertThat(response).as("Created branch").hasName(branchName).isNotLatest();
				branchMap.put(branchName, response.getUuid());
			}, COMPLETED, 1);

		}

		for (int i = 0; i < 2; i++) {
			for (Map.Entry<String, String> entry : branchMap.entrySet()) {
				String branchName = entry.getKey();
				String branchUuid = entry.getValue();

				expect(PROJECT_LATEST_BRANCH_UPDATED).match(1, ProjectBranchEventModel.class, event -> {
					ProjectReference project = event.getProject();
					assertEquals("Project name not correct in event.", PROJECT_NAME, project.getName());
					assertEquals("Project uuid not correct in event.", projectUuid(), project.getUuid());
					assertEquals("Branch name not correct in event.", branchName, event.getName());
					assertEquals("Branch uuid not correct in event.", branchUuid, event.getUuid());
				});

				BranchResponse response = call(() -> client().setLatestBranch(PROJECT_NAME, branchUuid));
				assertThat(response).as("Latest branch").hasUuid(branchUuid).hasName(branchName).isLatest();
				awaitEvents();

				BranchListResponse updatedProjectBranches = call(() -> client().findBranches(PROJECT_NAME));
				assertThat(updatedProjectBranches.getData().stream().filter(BranchResponse::getLatest).collect(Collectors.toList()))
					.as("New latest branches")
					.usingElementComparatorIgnoringFields("creator", "editor", "permissions", "rolePerms").containsOnly(response);
			}
		}
	}

	@Test
	public void testSetLatestNoPerm() {
		revokeAdmin();
		try (Tx tx = tx()) {
			RoleDao roleDao = tx.roleDao();
			roleDao.revokePermissions(role(), project().getInitialBranch(), UPDATE_PERM);
			tx.success();
		}
		call(() -> client().setLatestBranch(PROJECT_NAME, initialBranchUuid()), FORBIDDEN, "error_missing_perm", initialBranchUuid(),
			UPDATE_PERM.getRestPerm().getName());
	}

	@Test
	public void testReadNoLatest() {
		BranchResponse response = call(
			() -> client().findBranchByUuid(PROJECT_NAME, initialBranchUuid(), new GenericParametersImpl().setFields("uuid", "name")));
		assertThat(response.getLatest()).as("Latest flag").isNull();
	}

	@Test
	public void testReadLatest() {
		BranchResponse response = call(
			() -> client().findBranchByUuid(PROJECT_NAME, initialBranchUuid(), new GenericParametersImpl().setFields("uuid", "name", "latest")));
		assertThat(response.getLatest()).as("Latest flag").isNotNull().isTrue();
	}

	@Test
	@Override
	public void testDeleteByUUID() throws Exception {
		BranchResponse branch = createBranchWithMigration("ToBeDeleted", false, null);

		expect(BRANCH_DELETED).match(1, BranchMeshEventModel.class, event -> {
			assertThat(event.getUuid()).as("Event uuid").isEqualTo(branch.getUuid());
			assertThat(event.getName()).as("Event name").isEqualTo("ToBeDeleted");
			assertThat(event.getProject().getUuid()).as("Event project").isEqualTo(projectUuid());
		});

		call(() -> client().deleteBranch(PROJECT_NAME, branch.getUuid()));
		awaitEvents();

		call(() -> client().findBranchByUuid(PROJECT_NAME, branch.getUuid()), NOT_FOUND, "object_not_found_for_uuid", branch.getUuid());
		BranchListResponse list = call(() -> client().findBranches(PROJECT_NAME));
		assertThat(list.getData()).as("Remaining branches").extracting(BranchResponse::getUuid).containsExactly(initialBranchUuid());
		assertNull("The branch must be removed from the database",
			tx(tx -> {
				return tx.branchDao().findByUuid(tx.projectDao().findByUuid(projectUuid()), branch.getUuid());
			}));
	}

	@Test
	@Override
	public void testDeleteByUUIDWithNoPermission() throws Exception {
		BranchResponse branch = createBranchWithMigration("ToBeDeleted", false, null);
		tx(tx -> {
			RoleDao roleDao = tx.roleDao();
			HibBranch hibBranch = tx.branchDao().findByUuid(project(), branch.getUuid());
			roleDao.revokePermissions(role(), hibBranch, DELETE_PERM);
		});

		call(() -> client().deleteBranch(PROJECT_NAME, branch.getUuid()), FORBIDDEN, "error_missing_perm", branch.getUuid(),
			DELETE_PERM.getRestPerm().getName());
		call(() -> client().findBranchByUuid(PROJECT_NAME, branch.getUuid()));
	}

	@Test
	public void testDeleteLatestBranch() {
		BranchResponse latest = createBranchWithMigration("Latest", true, null);

		call(() -> client().deleteBranch(PROJECT_NAME, latest.getUuid()), BAD_REQUEST, "branch_error_delete_latest", "Latest");
		call(() -> client().findBranchByUuid(PROJECT_NAME, latest.getUuid()));
	}

	@Test
	public void testDeleteLastBranch() {
		// the only branch of the project is always the latest branch
		call(() -> client().deleteBranch(PROJECT_NAME, initialBranchUuid()), BAD_REQUEST, "branch_error_delete_latest", INITIAL_BRANCH_NAME);
		call(() -> client().findBranchByUuid(PROJECT_NAME, initialBranchUuid()));
	}

	@Test
	public void testDeleteBaseBranch() {
		BranchResponse base = createBranchWithMigration("Base", false, null);
		BranchResponse next = createBranchWithMigration("Next", false, base.getUuid());

		call(() -> client().deleteBranch(PROJECT_NAME, base.getUuid()), BAD_REQUEST, "branch_error_delete_has_next_branches", "Base");
		call(() -> client().findBranchByUuid(PROJECT_NAME, base.getUuid()));

		// after deleting the next branch, the base branch can be deleted
		call(() -> client().deleteBranch(PROJECT_NAME, next.getUuid()));
		call(() -> client().deleteBranch(PROJECT_NAME, base.getUuid()));
		call(() -> client().findBranchByUuid(PROJECT_NAME, base.getUuid()), NOT_FOUND, "object_not_found_for_uuid", base.getUuid());
	}

	@Test
	public void testDeleteBranchContents() {
		String initialUuid = initialBranchUuid();
		String parentUuid = tx(() -> folder("2015").getUuid());
		String redTagUuid = tx(() -> tag("red").getUuid());
		String blueTagUuid = tx(() -> tag("blue").getUuid());

		// node, which exists in the initial branch (and will be shared with the new branch)
		NodeResponse shared = createFolder(parentUuid, initialUuid, "shared");
		call(() -> client().publishNode(PROJECT_NAME, shared.getUuid(), new VersioningParametersImpl().setBranch(initialUuid)));
		call(() -> client().addTagToNode(PROJECT_NAME, shared.getUuid(), redTagUuid, new VersioningParametersImpl().setBranch(initialUuid)));

		BranchResponse branch = createBranchWithMigration("ToBeDeleted", false, null);
		String branchUuid = branch.getUuid();

		// state of the shared node in the initial branch before modifying the new branch
		NodeResponse sharedBefore = call(() -> client().findNodeByUuid(PROJECT_NAME, shared.getUuid(), new VersioningParametersImpl().setBranch(initialUuid).draft()));
		NodeVersionsResponse versionsBefore = call(() -> client().listNodeVersions(PROJECT_NAME, shared.getUuid(), new VersioningParametersImpl().setBranch(initialUuid)));
		TagListResponse tagsBefore = call(() -> client().findTagsForNode(PROJECT_NAME, shared.getUuid(), new VersioningParametersImpl().setBranch(initialUuid)));

		// modify the shared node in the new branch (new versions on top of the shared version) and tag it there
		NodeUpdateRequest update = new NodeUpdateRequest();
		update.setLanguage("en");
		update.setVersion(sharedBefore.getVersion());
		update.getFields().put("name", new StringFieldImpl().setString("changed in branch"));
		call(() -> client().updateNode(PROJECT_NAME, shared.getUuid(), update, new VersioningParametersImpl().setBranch(branchUuid)));
		call(() -> client().publishNode(PROJECT_NAME, shared.getUuid(), new VersioningParametersImpl().setBranch(branchUuid)));
		call(() -> client().addTagToNode(PROJECT_NAME, shared.getUuid(), blueTagUuid, new VersioningParametersImpl().setBranch(branchUuid)));

		// node, which only exists in the new branch
		NodeResponse branchOnly = createFolder(parentUuid, branchUuid, "branchonly");
		call(() -> client().publishNode(PROJECT_NAME, branchOnly.getUuid(), new VersioningParametersImpl().setBranch(branchUuid)));

		call(() -> client().deleteBranch(PROJECT_NAME, branchUuid));

		// the node, which only existed in the deleted branch, is gone
		assertNull("The node, which only existed in the deleted branch, must be deleted",
			tx(tx -> {
				return tx.nodeDao().findByUuid(tx.projectDao().findByUuid(projectUuid()), branchOnly.getUuid());
			}));

		// the shared node is unchanged in the initial branch
		NodeResponse sharedAfter = call(() -> client().findNodeByUuid(PROJECT_NAME, shared.getUuid(), new VersioningParametersImpl().setBranch(initialUuid).draft()));
		assertEquals("Draft version in the initial branch", sharedBefore.getVersion(), sharedAfter.getVersion());
		assertEquals("Name in the initial branch", "shared", sharedAfter.getFields().getStringField("name").getString());
		NodeResponse sharedPublished = call(() -> client().findNodeByUuid(PROJECT_NAME, shared.getUuid(), new VersioningParametersImpl().setBranch(initialUuid).published()));
		assertEquals("Published name in the initial branch", "shared", sharedPublished.getFields().getStringField("name").getString());

		// the version history in the initial branch is intact
		NodeVersionsResponse versionsAfter = call(() -> client().listNodeVersions(PROJECT_NAME, shared.getUuid(), new VersioningParametersImpl().setBranch(initialUuid)));
		assertEquals("Versions in the initial branch", describeVersions(versionsBefore), describeVersions(versionsAfter));
		// the version, which was the root of the deleted branch, is no longer a branch root. The branch root flags of all other versions are unchanged
		Map<String, Boolean> branchRootsBefore = versionsBefore.getVersions().get("en").stream()
			.collect(Collectors.toMap(VersionInfo::getVersion, VersionInfo::getBranchRoot));
		Map<String, Boolean> branchRootsAfter = versionsAfter.getVersions().get("en").stream()
			.collect(Collectors.toMap(VersionInfo::getVersion, VersionInfo::getBranchRoot));
		assertEquals("Branch root flag of the root version of the deleted branch before deletion", true, branchRootsBefore.get(sharedBefore.getVersion()));
		Map<String, Boolean> expectedBranchRootsAfter = new HashMap<>(branchRootsBefore);
		expectedBranchRootsAfter.put(sharedBefore.getVersion(), false);
		assertEquals("Branch root flags after deletion", expectedBranchRootsAfter, branchRootsAfter);

		// the tags in the initial branch are intact
		TagListResponse tagsAfter = call(() -> client().findTagsForNode(PROJECT_NAME, shared.getUuid(), new VersioningParametersImpl().setBranch(initialUuid)));
		assertThat(tagsAfter.getData()).as("Tags in the initial branch").extracting(t -> t.getUuid())
			.containsExactlyInAnyOrderElementsOf(tagsBefore.getData().stream().map(t -> t.getUuid()).collect(Collectors.toList()));
		assertThat(tagsAfter.getData()).as("Tags in the initial branch").extracting(t -> t.getUuid()).doesNotContain(blueTagUuid);
	}

	/**
	 * Describe the versions of the response (language, version number, creation, creator, draft and published flag), without the branch root flag.
	 *
	 * @param response versions response
	 * @return list of version descriptions
	 */
	private List<String> describeVersions(NodeVersionsResponse response) {
		return response.getVersions().entrySet().stream()
			.flatMap(entry -> entry.getValue().stream()
				.map(v -> String.join("|", entry.getKey(), v.getVersion(), v.getCreated(), v.getCreator().getUuid(),
					String.valueOf(v.getDraft()), String.valueOf(v.getPublished()))))
			.sorted()
			.collect(Collectors.toList());
	}

	/**
	 * Create a branch and wait for the branch migration to finish.
	 *
	 * @param name name of the branch
	 * @param latest whether the branch shall become the latest branch
	 * @param baseBranchUuid optional uuid of the base branch (null for the latest branch)
	 * @return created branch
	 */
	private BranchResponse createBranchWithMigration(String name, boolean latest, String baseBranchUuid) {
		BranchCreateRequest request = new BranchCreateRequest();
		request.setName(name);
		request.setLatest(latest);
		if (baseBranchUuid != null) {
			request.setBaseBranch(new BranchReference().setUuid(baseBranchUuid));
		}
		AtomicReference<BranchResponse> created = new AtomicReference<>();
		waitForJob(() -> created.set(call(() -> client().createBranch(PROJECT_NAME, request))));
		return created.get();
	}

	/**
	 * Create a folder node in the given branch.
	 *
	 * @param parentUuid uuid of the parent node
	 * @param branchUuid uuid of the branch
	 * @param name name of the folder
	 * @return created node
	 */
	private NodeResponse createFolder(String parentUuid, String branchUuid, String name) {
		NodeCreateRequest request = new NodeCreateRequest();
		request.setParentNode(new NodeReference().setUuid(parentUuid));
		request.setSchema(new SchemaReferenceImpl().setName("folder"));
		request.setLanguage("en");
		request.getFields().put("name", new StringFieldImpl().setString(name));
		request.getFields().put("slug", new StringFieldImpl().setString(name));
		return call(() -> client().createNode(PROJECT_NAME, request, new VersioningParametersImpl().setBranch(branchUuid)));
	}

	// Tests for assignment of schema versions to branchs

	@Test
	public void testReadSchemaVersions() throws Exception {
		try (Tx tx = tx()) {
			BranchInfoSchemaList list = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));
			BranchSchemaInfo content = new BranchSchemaInfo(schemaContainer("content").getLatestVersion().transformToReference());
			BranchSchemaInfo folder = new BranchSchemaInfo(schemaContainer("folder").getLatestVersion().transformToReference());
			BranchSchemaInfo binaryContent = new BranchSchemaInfo(schemaContainer("binary_content").getLatestVersion().transformToReference());

			assertThat(list.getSchemas()).as("branch schema versions").usingElementComparatorOnFields("name", "uuid", "version").containsOnly(
				content, folder, binaryContent);
		}
	}

	@Test
	public void testAssignSchemaVersionViaSchemaUpdate() throws Exception {
		// create version 1 of a schema
		SchemaResponse schema = tx(() -> createSchema("schemaname"));

		// Assign schema to project
		call(() -> client().assignSchemaToProject(PROJECT_NAME, schema.getUuid()));

		// Generate version 2
		waitForJobs(() -> {
			updateSchema(schema.getUuid(), "newschemaname");
		}, COMPLETED, 1);

		// Assert that version 2 is assigned to branch
		BranchInfoSchemaList infoList = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(infoList.getSchemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchSchemaInfo().setName("newschemaname").setUuid(schema.getUuid()).setVersion("2.0"));

		// Generate version 3
		updateSchema(schema.getUuid(), "anothernewschemaname", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false));

		// Assert that version 2 is still assigned to branch
		infoList = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(infoList.getSchemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchSchemaInfo().setName("newschemaname").setUuid(schema.getUuid()).setVersion("2.0"));

		// Generate version 3 which should not be auto assigned to the project branch
		updateSchema(schema.getUuid(), "anothernewschemaname", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false).setBranchNames(
			INITIAL_BRANCH_NAME));

		// Assert that version 2 is still assigned to the branch
		infoList = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(infoList.getSchemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchSchemaInfo().setName("newschemaname").setUuid(schema.getUuid()).setVersion("2.0"));

		// Generate version 4
		waitForJobs(() -> {
			updateSchema(schema.getUuid(), "anothernewschemaname2", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(true));
		}, COMPLETED, 1);

		// Assert that version 4 is assigned to the branch
		infoList = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));

		assertThat(infoList.getSchemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchSchemaInfo().setName("anothernewschemaname2").setUuid(schema.getUuid()).setVersion("4.0"));

		// Generate version 5
		updateSchema(schema.getUuid(), "anothernewschemaname3", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(true).setBranchNames(
			"bla", "bogus", "moped"));

		// Assert that version 4 is still assigned to the branch since non of the names matches the project branch
		infoList = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(infoList.getSchemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchSchemaInfo().setName("anothernewschemaname2").setUuid(schema.getUuid()).setVersion("4.0"));
	}

	@Test
	public void testAssignSchemaVersion() throws Exception {
		// Grant admin perm
		grantAdmin();

		// create version 1 of a schema
		SchemaResponse schema = createSchema("schemaname");

		// assign schema to project
		expect(SCHEMA_BRANCH_ASSIGN).one().match(1, BranchSchemaAssignEventModel.class, event -> {
			BranchReference branchRef = event.getBranch();
			assertNotNull(branchRef);
			assertEquals(PROJECT_NAME, branchRef.getName());
			assertEquals(initialBranchUuid(), branchRef.getUuid());

			SchemaReference schemaRef = event.getSchema();
			assertEquals(schema.getName(), schemaRef.getName());
			assertEquals(schema.getUuid(), schemaRef.getUuid());
			assertEquals("1.0", schema.getVersion());

			ProjectReference projectRef = event.getProject();
			assertEquals(PROJECT_NAME, projectRef.getName());
			assertEquals(projectUuid(), projectRef.getUuid());
		});
		call(() -> client().assignSchemaToProject(PROJECT_NAME, schema.getUuid()));
		awaitEvents();

		// generate version 2
		expect(SCHEMA_BRANCH_ASSIGN).none();
		updateSchema(schema.getUuid(), "newschemaname", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false));
		awaitEvents();

		// generate version 3
		expect(SCHEMA_BRANCH_ASSIGN).none();
		updateSchema(schema.getUuid(), "anothernewschemaname", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false));
		awaitEvents();

		// check that version 1 is assigned to branch
		BranchInfoSchemaList list = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getSchemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchSchemaInfo().setName("schemaname").setUuid(schema.getUuid()).setVersion("1.0"));

		// assign version 2 to the branch
		expect(SCHEMA_BRANCH_ASSIGN).one().match(1, BranchSchemaAssignEventModel.class, event -> {
			BranchReference branchRef = event.getBranch();
			assertNotNull(branchRef);
			assertEquals(PROJECT_NAME, branchRef.getName());
			assertEquals(initialBranchUuid(), branchRef.getUuid());

			SchemaReference schemaRef = event.getSchema();
			assertEquals("newschemaname", schemaRef.getName());
			assertEquals(schema.getUuid(), schemaRef.getUuid());
			assertEquals("2.0", schemaRef.getVersion());

			ProjectReference projectRef = event.getProject();
			assertEquals(PROJECT_NAME, projectRef.getName());
			assertEquals(projectUuid(), projectRef.getUuid());
		});
		expect(SCHEMA_MIGRATION_FINISHED).one();
		expect(SCHEMA_MIGRATION_START).one();
		BranchInfoSchemaList info = new BranchInfoSchemaList();
		info.getSchemas().add(new BranchSchemaInfo().setUuid(schema.getUuid()).setVersion("2.0"));
		waitForJobs(() -> {
			call(() -> client().assignBranchSchemaVersions(PROJECT_NAME, initialBranchUuid(), info));
		}, COMPLETED, 1);
		awaitEvents();

		JobListResponse jobList = adminCall(() -> client().findJobs());
		JobResponse job = jobList.getData().stream().filter(j -> j.getProperties().get("schemaUuid").equals(schema.getUuid())).findAny().get();

		BranchInfoSchemaList schemaList = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));
		BranchSchemaInfo schemaInfo = schemaList.getSchemas().stream().filter(s -> s.getUuid().equals(schema.getUuid())).findFirst().get();
		assertEquals(COMPLETED, schemaInfo.getMigrationStatus());
		assertEquals(job.getUuid(), schemaInfo.getJobUuid());

		list = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getSchemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchSchemaInfo().setName("newschemaname").setUuid(schema.getUuid()).setVersion("2.0"));
	}

	@Test
	public void testAssignBogusSchemaVersion() throws Exception {
		call(() -> client().assignBranchSchemaVersions(PROJECT_NAME, initialBranchUuid(), new SchemaReferenceImpl().setName("content").setVersion(
			"4711.0")), BAD_REQUEST, "error_schema_reference_not_found", "content", "-", "4711.0");
	}

	@Test
	public void testAssignBogusSchemaUuid() throws Exception {
		call(() -> client().assignBranchSchemaVersions(PROJECT_NAME, initialBranchUuid(), new SchemaReferenceImpl().setUuid("bogusuuid").setVersion(
			"1.0")), BAD_REQUEST, "error_schema_reference_not_found", "-", "bogusuuid", "1.0");
	}

	@Test
	public void testAssignBogusSchemaName() throws Exception {
		call(() -> client().assignBranchSchemaVersions(PROJECT_NAME, initialBranchUuid(), new SchemaReferenceImpl().setName("bogusname").setVersion(
			"1.0")), BAD_REQUEST, "error_schema_reference_not_found", "bogusname", "-", "1.0");
	}

	@Test
	public void testAssignUnassignedSchemaVersion() throws Exception {
		final String schemaName = "schemaname";
		try (Tx tx = tx()) {
			createSchema(schemaName);
			tx.success();
		}

		call(() -> client().assignBranchSchemaVersions(PROJECT_NAME, initialBranchUuid(), new SchemaReferenceImpl().setName(schemaName).setVersion(
			"1.0")), BAD_REQUEST, "error_schema_reference_not_found", schemaName, "-", "1.0");
	}

	@Test
	public void testAssignOlderSchemaVersion() throws Exception {
		String schemaUuid;
		try (Tx tx = tx()) {
			// create version 1 of a schema
			SchemaResponse schema = createSchema("schemaname");
			schemaUuid = schema.getUuid();
			// generate version 2
			updateSchema(schema.getUuid(), "newschemaname");

			// assign schema to project
			call(() -> client().assignSchemaToProject(PROJECT_NAME, schema.getUuid()));
			tx.success();
		}
		// try to downgrade schema version
		call(() -> client().assignBranchSchemaVersions(PROJECT_NAME, initialBranchUuid(), new SchemaReferenceImpl().setUuid(schemaUuid).setVersion(
			"1.0")), BAD_REQUEST, "branch_error_downgrade_schema_version", "schemaname", "2.0", "1.0");

	}

	@Test
	public void testAssignSchemaVersionNoPermission() throws Exception {
		revokeAdmin();
		try (Tx tx = tx()) {
			RoleDao roleDao = tx.roleDao();
			HibProject project = project();
			roleDao.revokePermissions(role(), project.getInitialBranch(), UPDATE_PERM);
			tx.success();
		}

		call(() -> client().assignBranchSchemaVersions(PROJECT_NAME, initialBranchUuid(), new SchemaReferenceImpl().setName("content").setVersion(
			"1.0")), FORBIDDEN, "error_missing_perm", initialBranchUuid(), UPDATE_PERM.getRestPerm().getName());
	}

	@Test
	public void testAssignLatestSchemaVersion() throws Exception {
		String schemaUuid;
		try (Tx tx = tx()) {
			// create version 1 of a schema
			SchemaResponse schema = createSchema("schemaname");
			schemaUuid = schema.getUuid();

			// assign schema to project
			call(() -> client().assignSchemaToProject(PROJECT_NAME, schema.getUuid()));

			// generate version 2
			updateSchema(schema.getUuid(), "newschemaname", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false));

			// generate version 3
			updateSchema(schema.getUuid(), "anothernewschemaname", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false));
			tx.success();
		}

		// check that version 1 is assigned to branch
		BranchInfoSchemaList list = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getSchemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchSchemaInfo().setName("schemaname").setUuid(schemaUuid).setVersion("1.0"));

		// assign latest version to the branch
		BranchInfoSchemaList info = new BranchInfoSchemaList();
		info.getSchemas().add(new BranchSchemaInfo().setUuid(schemaUuid));
		call(() -> client().assignBranchSchemaVersions(PROJECT_NAME, initialBranchUuid(), info));

		// assert
		list = call(() -> client().getBranchSchemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getSchemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchSchemaInfo().setName("anothernewschemaname").setUuid(schemaUuid).setVersion("3.0"));

	}

	// Tests for assignment of microschema versions to branchs

	@Test
	public void testReadMicroschemaVersions() throws Exception {
		BranchMicroschemaInfo vcard = new BranchMicroschemaInfo(db().tx(() -> microschemaContainer("vcard").getLatestVersion()
			.transformToReference()));
		BranchMicroschemaInfo captionedImage = new BranchMicroschemaInfo(db().tx(() -> microschemaContainer("captionedImage").getLatestVersion()
			.transformToReference()));
		BranchInfoMicroschemaList list = call(() -> client().getBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getMicroschemas()).as("branch microschema versions").usingElementComparatorOnFields("name", "uuid", "version").containsOnly(
			vcard, captionedImage);
	}

	@Test
	public void testAssignMicroschemaVersion() throws Exception {
		// create version 1 of a microschema
		MicroschemaResponse microschema = tx(() -> createMicroschema("microschemaname"));

		// assign microschema to project
		call(() -> client().assignMicroschemaToProject(PROJECT_NAME, microschema.getUuid()));

		// generate version 2
		updateMicroschema(microschema.getUuid(), "newmicroschemaname", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false));

		// generate version 3
		updateMicroschema(microschema.getUuid(), "anothernewmicroschemaname", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false));

		// check that version 1 is assigned to branch
		BranchInfoMicroschemaList list = call(() -> client().getBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getMicroschemas()).as("Initial microschema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchMicroschemaInfo(new MicroschemaReferenceImpl().setName("microschemaname").setUuid(microschema.getUuid()).setVersion(
				"1.0")));

		BranchInfoMicroschemaList info = new BranchInfoMicroschemaList();
		info.add(new MicroschemaReferenceImpl().setUuid(microschema.getUuid()).setVersion("2.0"));

		expect(MICROSCHEMA_BRANCH_ASSIGN).match(1, BranchMicroschemaAssignModel.class, event -> {
			BranchReference branch = event.getBranch();
			assertNotNull("The branch reference was missing in the assignment event.", branch);
			assertEquals("Branch name did not match.", PROJECT_NAME, branch.getName());
			assertEquals("Branch uuid did not match.", initialBranchUuid(), branch.getUuid());

			MicroschemaReference schemaRef = event.getSchema();
			assertEquals("Version did not match.", "2.0", schemaRef.getVersion());
			assertEquals("Microschema name did not match.", "newmicroschemaname", schemaRef.getName());
			assertEquals("Microschema uuid did not match.", microschema.getUuid(), schemaRef.getUuid());
		});

		// assign version 2 to the branch
		waitForJobs(() -> {
			call(() -> client().assignBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid(), info));
		}, COMPLETED, 1);

		awaitEvents();

		// assert
		list = call(() -> client().getBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getMicroschemas()).as("Initial microschema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchMicroschemaInfo(new MicroschemaReferenceImpl().setName("newmicroschemaname").setUuid(microschema.getUuid()).setVersion(
				"2.0")));
	}

	@Test
	public void testAssignMicroschemaVersionViaMicroschemaUpdate() throws Exception {
		// create version 1 of a microschema
		MicroschemaResponse microschema = tx(() -> createMicroschema("microschemaname"));

		// assign microschema to project
		call(() -> client().assignMicroschemaToProject(PROJECT_NAME, microschema.getUuid()));

		// generate version 2
		waitForJobs(() -> {
			updateMicroschema(microschema.getUuid(), "newmicroschemaname", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(true));
		}, COMPLETED, 1);

		// generate version 3
		waitForJobs(() -> {
			updateMicroschema(microschema.getUuid(), "anothernewmicroschemaname");
		}, COMPLETED, 1);

		// check that version 3 is assigned to branch
		BranchInfoMicroschemaList list = call(() -> client().getBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getMicroschemas()).as("Initial microschema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchMicroschemaInfo(new MicroschemaReferenceImpl().setName("anothernewmicroschemaname").setUuid(microschema.getUuid())
				.setVersion("3.0")));
	}

	@Test
	public void testAssignBogusMicroschemaVersion() throws Exception {
		call(() -> client().assignBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid(), new MicroschemaReferenceImpl().setName("vcard")
			.setVersion("4711")), BAD_REQUEST, "error_microschema_reference_not_found", "vcard", "-", "4711");
	}

	@Test
	public void testAssignBogusMicroschemaUuid() throws Exception {
		call(() -> client().assignBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid(), new MicroschemaReferenceImpl().setUuid("bogusuuid")
			.setVersion("1.0")), BAD_REQUEST, "error_microschema_reference_not_found", "-", "bogusuuid", "1.0");
	}

	@Test
	public void testAssignBogusMicroschemaName() throws Exception {
		call(() -> client().assignBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid(), new MicroschemaReferenceImpl().setName("bogusname")
			.setVersion("1.0")), BAD_REQUEST, "error_microschema_reference_not_found", "bogusname", "-", "1.0");
	}

	@Test
	public void testAssignUnassignedMicroschemaVersion() throws Exception {
		try (Tx tx = tx()) {
			SchemaVersionModel schema = createSchema("microschemaname");

			call(() -> client().assignBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid(), new MicroschemaReferenceImpl().setName(schema
				.getName()).setVersion(schema.getVersion())), BAD_REQUEST, "error_microschema_reference_not_found", schema.getName(), "-", schema
					.getVersion());
		}
	}

	@Test
	public void testAssignOlderMicroschemaVersion() throws Exception {

		// create version 1 of a microschema
		MicroschemaResponse microschema = createMicroschema("microschemaname");

		// generate version 2
		updateMicroschema(microschema.getUuid(), "newmicroschemaname");

		// assign microschema to project
		call(() -> client().assignMicroschemaToProject(PROJECT_NAME, microschema.getUuid()));

		// try to downgrade microschema version
		call(() -> client().assignBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid(), new MicroschemaReferenceImpl().setUuid(microschema
			.getUuid()).setVersion("1.0")), BAD_REQUEST, "branch_error_downgrade_microschema_version", "microschemaname", "2.0", "1.0");

	}

	@Test
	public void testAssignMicroschemaVersionNoPermission() throws Exception {
		revokeAdmin();
		try (Tx tx = tx()) {
			RoleDao roleDao = tx.roleDao();
			HibProject project = project();
			roleDao.revokePermissions(role(), project.getInitialBranch(), UPDATE_PERM);
			tx.success();
		}
		call(() -> client().assignBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid(), new MicroschemaReferenceImpl().setName("vcard")
			.setVersion("1.0")), FORBIDDEN, "error_missing_perm", initialBranchUuid(), UPDATE_PERM.getRestPerm().getName());
	}

	@Test
	public void testMigrateBranchSchemas() {
		// TODO Assign schema versions to the branch and delay the actual migration
		// https://github.com/gentics/mesh/issues/374
		call(() -> client().migrateBranchSchemas(PROJECT_NAME, initialBranchUuid()));
	}

	@Test
	public void testBranchMicroschemas() {
		// TODO Assign schema versions to the branch and delay the actual migration
		// https://github.com/gentics/mesh/issues/374
		call(() -> client().migrateBranchMicroschemas(PROJECT_NAME, initialBranchUuid()));
	}

	@Test
	public void testAssignLatestMicroschemaVersion() throws Exception {
		// create version 1 of a microschema
		MicroschemaResponse microschema = tx(() -> createMicroschema("microschemaname"));

		// Assign microschema to project
		call(() -> client().assignMicroschemaToProject(PROJECT_NAME, microschema.getUuid()));

		// Generate version 2
		waitForJobs(() -> {
			updateMicroschema(microschema.getUuid(), "newmicroschemaname");
		}, COMPLETED, 1);

		// Assert that version 2 is assigned to branch
		BranchInfoMicroschemaList list = call(() -> client().getBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getMicroschemas()).as("Initial microschema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchMicroschemaInfo(new MicroschemaReferenceImpl().setName("newmicroschemaname").setUuid(microschema.getUuid()).setVersion(
				"2.0")));

		// Generate version 3 which should not be auto assigned to the project branch
		updateMicroschema(microschema.getUuid(), "anothernewschemaname", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false));

		// Assert that version 2 is still assigned to branch
		list = call(() -> client().getBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getMicroschemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchMicroschemaInfo(new MicroschemaReferenceImpl().setName("newmicroschemaname").setUuid(microschema.getUuid()).setVersion(
				"2.0")));

		// Generate version 4
		updateMicroschema(microschema.getUuid(), "anothernewschemaname1", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(true)
			.setBranchNames(INITIAL_BRANCH_NAME));

		// Assert that version 4 is assigned to the branch
		list = call(() -> client().getBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getMicroschemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchMicroschemaInfo(new MicroschemaReferenceImpl().setName("anothernewschemaname1").setUuid(microschema.getUuid())
				.setVersion("4.0")));

		// Generate version 5
		waitForJobs(() -> {
			updateMicroschema(microschema.getUuid(), "anothernewschemaname2", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(true));
		}, COMPLETED, 1);

		// Assert that version 5
		list = call(() -> client().getBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getMicroschemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchMicroschemaInfo(new MicroschemaReferenceImpl().setName("anothernewschemaname2").setUuid(microschema.getUuid())
				.setVersion("5.0")));

		// Generate version 6
		updateMicroschema(microschema.getUuid(), "anothernewschemaname3", new SchemaUpdateParametersImpl().setUpdateAssignedBranches(true)
			.setBranchNames("bla", "bogus", "moped"));

		// Assert that version 4 is still assigned to the branch since non of the names matches the project branch
		list = call(() -> client().getBranchMicroschemaVersions(PROJECT_NAME, initialBranchUuid()));
		assertThat(list.getMicroschemas()).as("Initial schema versions").usingElementComparatorOnFields("name", "uuid", "version").contains(
			new BranchMicroschemaInfo(new MicroschemaReferenceImpl().setName("anothernewschemaname2").setUuid(microschema.getUuid())
				.setVersion("5.0")));

	}

	/**
	 * Test for https://github.com/gentics/mesh/issues/521
	 */
	@Test
	public void testNodeMigrationToNewBranch() {
		// Using folder schema
		// Using initial branch
		NodeResponse node = createNode("name", new StringFieldImpl().setString("name"));
		addSchemaField();
		waitForJobs(() -> {
			BranchCreateRequest request = new BranchCreateRequest();
			request.setName("branch1");
			call(() -> client().createBranch(PROJECT_NAME, request));
		}, JobStatus.COMPLETED, 2);
		NodeResponse originalNode = call(
			() -> client().findNodeByUuid(PROJECT_NAME, node.getUuid(), new VersioningParametersImpl().setBranch(INITIAL_BRANCH_NAME)));
		NodeResponse migratedNode = call(() -> client().findNodeByUuid(PROJECT_NAME, node.getUuid()));

		assertThat(originalNode).hasSchemaVersion("folder", "1.0");
		assertThat(migratedNode).hasSchemaVersion("folder", "2.0");

		assertThat(originalNode).hasVersion("0.1");
		assertThat(migratedNode).hasVersion("0.2");
	}

	private void addSchemaField() {
		SchemaResponse folder = getSchemaByName("folder");
		SchemaUpdateRequest request = folder.toUpdateRequest();
		request.getFields().add(new StringFieldSchemaImpl().setName("testField"));
		call(() -> client().updateSchema(folder.getUuid(), request,
			new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false)));
	}

	@Test
	public void testUnassignedMigration() {
		updateFolderSchema(false);
		// No migration should happen
		this.migrateSchema();
	}

	private void updateFolderSchema(boolean immediate) {
		SchemaResponse schema = getSchemaByName("folder");

		SchemaUpdateRequest request = new SchemaUpdateRequest();
		request.setName(schema.getName());
		request.getFields().addAll(schema.getFields());
		request.getFields().add(new StringFieldSchemaImpl().setName("testField"));
		request.setContainer(true);

		ParameterProvider[] parameters = immediate
			? new ParameterProvider[] {}
			: new ParameterProvider[] { new SchemaUpdateParametersImpl().setUpdateAssignedBranches(false) };

		client().updateSchema(schema.getUuid(), request, parameters).toSingle().blockingGet();
	}

	private void migrateSchema() {
		client().migrateBranchSchemas(PROJECT_NAME, getCurrentBranch().getUuid()).toSingle().blockingGet();
	}

	private BranchResponse getCurrentBranch() {
		return client().findBranches(PROJECT_NAME)
			.toSingle()
			.to(TestUtils::listObservable)
			.blockingFirst();
	}
}
