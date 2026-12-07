package com.gentics.mesh.search.verticle.eventhandler;

import static com.gentics.mesh.core.rest.MeshEvent.BRANCH_CREATED;
import static com.gentics.mesh.core.rest.MeshEvent.BRANCH_DELETED;
import static com.gentics.mesh.core.rest.MeshEvent.BRANCH_UPDATED;
import static com.gentics.mesh.core.rest.common.ContainerType.DRAFT;
import static com.gentics.mesh.core.rest.common.ContainerType.PUBLISHED;
import static com.gentics.mesh.search.verticle.eventhandler.Util.requireType;
import static com.gentics.mesh.search.verticle.eventhandler.Util.toRequests;

import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;

import javax.inject.Inject;
import javax.inject.Singleton;

import com.gentics.mesh.core.data.branch.HibBranch;
import com.gentics.mesh.core.data.dao.ContentDao;
import com.gentics.mesh.core.data.project.HibProject;
import com.gentics.mesh.core.data.search.index.IndexInfo;
import com.gentics.mesh.core.data.search.request.DropIndexRequest;
import com.gentics.mesh.core.data.search.request.SearchRequest;
import com.gentics.mesh.core.rest.MeshEvent;
import com.gentics.mesh.core.rest.event.MeshProjectElementEventModel;
import com.gentics.mesh.search.index.node.NodeIndexHandlerImpl;
import com.gentics.mesh.search.verticle.MessageEvent;

import io.reactivex.Flowable;

/**
 * Event handler for branch search index related events.
 */
@Singleton
public class BranchEventHandler implements EventHandler {

	private final NodeIndexHandlerImpl nodeIndexHandler;

	private final MeshHelper helper;

	@Inject
	public BranchEventHandler(NodeIndexHandlerImpl nodeIndexHandler, MeshHelper helper) {
		this.nodeIndexHandler = nodeIndexHandler;
		this.helper = helper;
	}

	@Override
	public Flowable<SearchRequest> handle(MessageEvent messageEvent) {
		return Flowable.defer(() -> {
			MeshProjectElementEventModel model = requireType(MeshProjectElementEventModel.class, messageEvent.message);
			if (messageEvent.event == BRANCH_DELETED) {
				// drop all node indices of the branch. When the whole project was deleted, the project delete handler drops all node indices of the project
				String projectUuid = model.getProject().getUuid();
				boolean projectExists = helper.getDb().transactional(tx -> {
					return tx.projectDao().findByUuid(projectUuid) != null;
				}).runInNewTx();
				if (!projectExists) {
					return Flowable.empty();
				}
				return Flowable.just(
					new DropIndexRequest(ContentDao.composeIndexPattern(projectUuid, model.getUuid(), DRAFT)),
					new DropIndexRequest(ContentDao.composeIndexPattern(projectUuid, model.getUuid(), PUBLISHED)));
			} else {
				Map<String, Optional<IndexInfo>> map = helper.getDb().transactional(tx -> {
					HibProject project = tx.projectDao().findByUuid(model.getProject().getUuid());
					HibBranch branch = tx.branchDao().findByUuid(project, model.getUuid());
					return nodeIndexHandler.getIndices(project, branch).runInExistingTx(tx);
				}).runInNewTx();

				return toRequests(map);
			}
		});
	}

	@Override
	public Collection<MeshEvent> handledEvents() {
		return Arrays.asList(BRANCH_CREATED, BRANCH_UPDATED, BRANCH_DELETED);
	}
}
