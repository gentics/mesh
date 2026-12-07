package com.gentics.mesh.search;

import static com.gentics.mesh.test.ClientHelper.call;
import static com.gentics.mesh.test.TestDataProvider.PROJECT_NAME;
import static com.gentics.mesh.test.TestSize.FULL;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import com.gentics.mesh.core.rest.branch.BranchResponse;
import com.gentics.mesh.test.ElasticsearchTestMode;
import com.gentics.mesh.test.MeshTestSetting;

/**
 * Tests for the search indices of branches.
 */
@RunWith(Parameterized.class)
@MeshTestSetting(startServer = true, testSize = FULL)
public class BranchSearchEndpointTest extends AbstractMultiESTest {

	public BranchSearchEndpointTest(ElasticsearchTestMode elasticsearch) throws Exception {
		super(elasticsearch);
	}

	/**
	 * Test that deleting a branch drops the node indices of the branch, but keeps the indices of other branches.
	 *
	 * @throws Exception
	 */
	@Test
	public void testDeleteBranchDropsIndices() throws Exception {
		recreateIndices();

		AtomicReference<BranchResponse> created = new AtomicReference<>();
		waitForJob(() -> created.set(createBranchRest("ToBeDeleted", false)));
		String branchUuid = created.get().getUuid();
		waitForSearchIdleEvent();

		String branchIndexPrefix = "node-" + projectUuid() + "-" + branchUuid + "-";
		String initialBranchIndexPrefix = "node-" + projectUuid() + "-" + initialBranchUuid() + "-";

		Set<String> indicesBefore = searchProvider().listIndices().blockingGet();
		Set<String> branchIndices = indicesBefore.stream().filter(index -> index.startsWith(branchIndexPrefix)).collect(Collectors.toSet());
		assertThat(branchIndices).as("Node indices of the branch before deletion").isNotEmpty();
		assertThat(indicesBefore).as("Node indices of the initial branch before deletion").anyMatch(index -> index.startsWith(initialBranchIndexPrefix));

		call(() -> client().deleteBranch(PROJECT_NAME, branchUuid));
		waitForSearchIdleEvent();

		Set<String> indicesAfter = searchProvider().listIndices().blockingGet();
		assertThat(indicesAfter).as("Indices after deleting the branch").noneMatch(index -> index.startsWith(branchIndexPrefix));
		Set<String> expected = indicesBefore.stream().filter(index -> !branchIndices.contains(index)).collect(Collectors.toSet());
		assertThat(indicesAfter).as("Indices after deleting the branch").containsExactlyInAnyOrderElementsOf(expected);
	}
}
