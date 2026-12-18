package com.gentics.mesh.hibernate.data.dao;

import static com.gentics.mesh.core.rest.error.Errors.error;
import static com.gentics.mesh.hibernate.util.HibernateUtil.firstOrNull;
import static com.gentics.mesh.hibernate.util.HibernateUtil.inQueriesLimitForSplitting;
import static io.netty.handler.codec.http.HttpResponseStatus.NOT_FOUND;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import javax.inject.Inject;
import javax.inject.Singleton;

import org.apache.commons.lang3.tuple.Pair;
import org.hibernate.jpa.HibernateHints;

import com.gentics.graphqlfilter.filter.operation.FilterOperation;
import com.gentics.mesh.context.InternalActionContext;
import com.gentics.mesh.core.data.branch.HibBranch;
import com.gentics.mesh.core.data.branch.HibBranchMicroschemaVersion;
import com.gentics.mesh.core.data.branch.HibBranchSchemaVersion;
import com.gentics.mesh.core.data.dao.PersistingBranchDao;
import com.gentics.mesh.core.data.page.Page;
import com.gentics.mesh.core.data.perm.InternalPermission;
import com.gentics.mesh.core.data.project.HibProject;
import com.gentics.mesh.core.data.schema.HibMicroschemaVersion;
import com.gentics.mesh.core.data.schema.HibSchemaVersion;
import com.gentics.mesh.core.data.tag.HibTag;
import com.gentics.mesh.core.rest.branch.BranchResponse;
import com.gentics.mesh.core.result.Result;
import com.gentics.mesh.core.result.TraversalResult;
import com.gentics.mesh.data.dao.util.CommonDaoHelper;
import com.gentics.mesh.database.CurrentTransaction;
import com.gentics.mesh.database.HibernateTx;
import com.gentics.mesh.hibernate.data.domain.HibBranchImpl;
import com.gentics.mesh.hibernate.data.domain.HibBranchMicroschemaVersionEdgeImpl;
import com.gentics.mesh.hibernate.data.domain.HibBranchSchemaVersionEdgeImpl;
import com.gentics.mesh.hibernate.data.domain.HibJobImpl;
import com.gentics.mesh.hibernate.data.domain.HibMicroschemaVersionImpl;
import com.gentics.mesh.hibernate.data.domain.HibProjectImpl;
import com.gentics.mesh.hibernate.data.domain.HibSchemaVersionImpl;
import com.gentics.mesh.hibernate.data.permission.HibPermissionRoots;
import com.gentics.mesh.hibernate.event.EventFactory;
import com.gentics.mesh.hibernate.util.SplittingUtils;
import com.gentics.mesh.parameter.PagingParameters;
import com.gentics.mesh.util.CollectionUtil;
import com.gentics.mesh.util.UUIDUtil;

import dagger.Lazy;
import io.vertx.core.Vertx;
import jakarta.persistence.TypedQuery;

/**
 * Branch DAO implementation for Gentics Mesh.
 * 
 * @author plyhun
 *
 */
@Singleton
public class BranchDaoImpl extends AbstractHibRootDao<HibBranch, BranchResponse, HibBranchImpl, HibProject, HibProjectImpl> implements PersistingBranchDao {

	public static final String[] SORT_FIELDS = new String[] { "name" };

	@Inject
	public BranchDaoImpl(RootDaoHelper<HibBranch, HibBranchImpl, HibProject, HibProjectImpl> rootDaoHelper,
						 HibPermissionRoots permissionRoots, CommonDaoHelper commonDaoHelper,
						 CurrentTransaction currentTransaction, EventFactory eventFactory,
						 Lazy<Vertx> vertx) {
		super(rootDaoHelper, permissionRoots, commonDaoHelper, currentTransaction, eventFactory, vertx);
	}

	@Override
	public HibBranch createPersisted(HibProject root, String uuid, Consumer<HibBranch> inflater) {
		HibBranchImpl branch = daoHelper.create(uuid, b -> {
			b.setProject(root);
			inflater.accept(b);
		});
		((HibProjectImpl) root).addBranch(branch);
		return afterCreatedInDatabase(branch);
	}

	@Override
	public void onRootDeleted(HibProject root) {
		// before deleting all branches of the project, unset the initial and latest branch in the project
		HibProjectImpl hibProject = (HibProjectImpl) root;
		hibProject.setInitialBranch(null);
		hibProject.setLatestBranch(null);

		// also unset the "previousBranch" relation of all branches
		findAll(root).forEach(branch -> branch.setPreviousBranch(null));

		super.onRootDeleted(root);
	}

	@Override
	public HibBranch deleteBranchContent(HibProject project, HibBranch branch) {
		String uuid = branch.getUuid();

		// tags of nodes in the branch
		em().createQuery("delete from node_tag t where t.id.branchUUID = :branchuuid")
				.setParameter("branchuuid", branch.getId())
				.executeUpdate();

		// nodes and contents, which are only used in the branch
		HibernateTx.get().nodeDao().deleteAllFromBranch(project, branch);

		// deleting the nodes clears the persistence context. Re-attach the branch, so that its deletion cascades to the schema version edges
		HibBranch managed = em().find(HibBranchImpl.class, branch.getId());
		// the branch was deleted concurrently
		if (managed == null) {
			throw error(NOT_FOUND, "object_not_found_for_uuid", uuid);
		}
		return managed;
	}

	@Override
	public void deletePersisted(HibProject root, HibBranch entity) {
		em().createQuery("select j from job j where j.branch = :branch", HibJobImpl.class)
				.setParameter("branch", entity)
				.getResultStream()
				.forEach(job -> job.setBranch(null));
		currentTransaction.getTx().delete(entity);
	}

	@Override
	public Result<? extends HibBranch> findAll(HibProject project) {
		Stream<HibBranchImpl> branches = em().createNamedQuery("branch.findFromProject", HibBranchImpl.class)
				.setParameter("project", project)
				.getResultStream();

		return new TraversalResult<>(branches.iterator());
	}

	@Override
	public Page<? extends HibBranch> findAll(HibProject project, InternalActionContext ac, PagingParameters pagingInfo) {
		return rootDaoHelper.findAllInRoot(project, ac, pagingInfo, Optional.empty(), null, true);
	}

	@Override
	public Page<? extends HibBranch> findAll(HibProject project, InternalActionContext ac, PagingParameters pagingInfo, Predicate<HibBranch> extraFilter) {
		return rootDaoHelper.findAllInRoot(project, ac, pagingInfo, Optional.empty(), extraFilter, true);
	}

	@Override
	public Function<HibBranch, HibProject> rootGetter() {
		return HibBranch::getProject;
	}

	@Override
	public HibBranch findByName(HibProject project, String name) {
		return HibernateTx.get().data().mesh().branchCache().get(getCacheKey(project, name), key -> {
			return firstOrNull(
					em().createQuery("select b from branch b where b.name = :name and b.project = :project", HibBranchImpl.class)
							.setParameter("name", name)
							.setParameter("project", project)
					.setHint(HibernateHints.HINT_CACHEABLE, true)
			);
		});
	}

	@Override
	public HibBranch findConflictingBranch(HibBranch branch, String name) {
		return daoHelper.findByName(name);
	}

	@Override
	public String getAPIPath(HibBranch branch, InternalActionContext ac) {
		return branch.getAPIPath(ac);
	}

	@Override
	public HibBranchSchemaVersion connectToSchemaVersion(HibBranch branch, HibSchemaVersion version) {
		HibBranchSchemaVersionEdgeImpl schemaVersion = ((HibBranchImpl) branch).addSchemaVersion((HibSchemaVersionImpl) version);
		em().persist(schemaVersion);
		return schemaVersion;
	}

	@Override
	public HibBranchMicroschemaVersion connectToMicroschemaVersion(HibBranch branch, HibMicroschemaVersion version) {
		HibBranchMicroschemaVersionEdgeImpl microschemaVersion = ((HibBranchImpl) branch).addMicroschemaVersion((HibMicroschemaVersionImpl) version);
		em().persist(microschemaVersion);
		return microschemaVersion;
	}

	@Override
	public HibBranch getLatestBranch(HibProject project) {
		return project.getLatestBranch();
	}

	@Override
	public Stream<? extends HibBranch> findAllStream(HibProject root, InternalActionContext ac,
													 InternalPermission permission, PagingParameters paging, Optional<FilterOperation<?>> maybeFilter) {
		// TODO FIXME this fix belongs to PersistingTagDao
		if (paging == null) {
			paging = ac.getPagingParameters();
		}
		return StreamSupport.stream(rootDaoHelper.findAllInRoot(root, ac, paging, maybeFilter, null, permission).spliterator(), false);
	}

	@Override
	public long countAll(HibProject root, InternalActionContext ac, InternalPermission permission,
			PagingParameters paging, Optional<FilterOperation<?>> maybeFilter) {
		// TODO FIXME this fix belongs to PersistingTagDao
		if (paging == null) {
			paging = ac.getPagingParameters();
		}
		return rootDaoHelper.countAllInRoot(root, ac, paging, maybeFilter, permission);
	}

	@Override
	public Page<? extends HibBranch> findAllNoPerm(HibProject root, InternalActionContext ac,
												   PagingParameters pagingInfo) {
		return rootDaoHelper.findAllInRoot(root, ac, pagingInfo, Optional.empty(), null, false);
	}

	@Override
	public void addItem(HibProject root, HibBranch item) {
		((HibProjectImpl) root).addBranch(item);
	}

	@Override
	public void removeItem(HibProject root, HibBranch item) {
		((HibProjectImpl) root).removeBranch(item);
	}

	@Override
	public Class<? extends HibBranch> getPersistenceClass(HibProject root) {
		return HibBranchImpl.class;
	}

	@Override
	public HibBranch mergeIntoPersisted(HibProject root, HibBranch entity) {
		return em().merge(entity);
	}

	@Override
	public HibBranchSchemaVersion findBranchSchemaEdge(HibBranch branch, HibSchemaVersion schemaVersion) {
		TypedQuery<HibBranchSchemaVersionEdgeImpl> query = em().createQuery("select v from branch b " +
								"join b.schemaVersions v " +
								"where b = :branch and v.version.dbUuid = :schemaVersionDbUuid",
						HibBranchSchemaVersionEdgeImpl.class)
				.setParameter("branch", branch)
				.setParameter("schemaVersionDbUuid", UUIDUtil.toJavaUuid(schemaVersion.getUuid()));

		return firstOrNull(query.getResultStream());
	}

	@Override
	public HibBranchMicroschemaVersion findBranchMicroschemaEdge(HibBranch branch, HibMicroschemaVersion microschemaVersion) {
		TypedQuery<HibBranchMicroschemaVersionEdgeImpl> query = em().createQuery("select v from branch b " +
								"join b.microschemaVersions v " +
								"where b = :branch and v.version.dbUuid = :microSchemaVersionDbUuid",
						HibBranchMicroschemaVersionEdgeImpl.class)
				.setParameter("branch", branch)
				.setParameter("microSchemaVersionDbUuid", UUIDUtil.toJavaUuid(microschemaVersion.getUuid()));

		return firstOrNull(query.getResultStream());
	}

	@Override
	public HibBranch getInitialBranch(HibProject project) {
		return ((HibProjectImpl)project).getInitialBranch();
	}

	@Override
	public String[] getGraphQlSortingFieldNames(boolean noDependencies) {
		return Stream.of(
				Arrays.stream(super.getGraphQlSortingFieldNames(noDependencies)),
				Arrays.stream(SORT_FIELDS)					
			).flatMap(Function.identity()).toArray(String[]::new);
	}

	@Override
	public Map<HibBranch, Collection<? extends HibTag>> getTags(Collection<HibBranch> branches) {
		List<UUID> branchUuids = branches.stream().map(HibBranch::getId).map(UUID.class::cast).collect(Collectors.toList());

		Map<HibBranch, Collection<? extends HibTag>> result = new HashMap<>();
		result.putAll(SplittingUtils.splitAndMergeInMapOfLists(branchUuids, inQueriesLimitForSplitting(1), (uuids) -> {
			@SuppressWarnings("unchecked")
			List<Object[]> resultList = em().createNamedQuery("branch.findtagsforbranches")
					.setParameter("branchUuids", uuids)
					.getResultList();

			return resultList.stream()
					.map(tuples -> Pair.of((HibBranch)tuples[0], (HibTag)tuples[1]))
					.collect(Collectors.groupingBy(Pair::getKey, Collectors.mapping(Pair::getValue, Collectors.toList())));
		}));
		return CollectionUtil.addFallbackValueForMissingKeys(result, branches, new ArrayList<>());
	}

	@Override
	public Result<? extends HibSchemaVersion> findActiveSchemaVersions(HibBranch branch) {
		return new TraversalResult<HibSchemaVersion>(em()
				.createQuery("select e.version from branch_schema_version_edge e where e.branch = :branch and active = :active", HibSchemaVersionImpl.class)
				.setParameter("branch", branch)
				.setParameter("active", true)
				.getResultList());
	}

	@Override
	public Result<? extends HibBranchSchemaVersion> findActiveSchemaVersionEdges(HibBranch branch) {
		return new TraversalResult<HibBranchSchemaVersion>(em()
				.createQuery("select e from branch_schema_version_edge e where e.branch = :branch and active = :active", HibBranchSchemaVersionEdgeImpl.class)
				.setParameter("branch", branch)
				.setParameter("active", true)
				.getResultList());
	}

	@Override
	public Result<? extends HibMicroschemaVersion> findActiveMicroschemaVersions(HibBranch branch) {
		return new TraversalResult<HibMicroschemaVersion>(em()
				.createQuery("select e.version from branch_microschema_version_edge e where e.branch = :branch and active = :active", HibMicroschemaVersion.class)
				.setParameter("branch", branch)
				.setParameter("active", true)
				.getResultList());
	}

	@Override
	public Result<? extends HibBranchMicroschemaVersion> findActiveMicroschemaVersionEdges(HibBranch branch) {
		return new TraversalResult<HibBranchMicroschemaVersion>(em()
				.createQuery("select e from branch_microschema_version_edge e where e.branch = :branch and active = :active", HibBranchMicroschemaVersionEdgeImpl.class)
				.setParameter("branch", branch)
				.setParameter("active", true)
				.getResultList());
	}
}
