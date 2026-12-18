package com.gentics.mesh.search.index.node;

import static com.gentics.mesh.core.rest.common.ContainerType.DRAFT;
import static com.gentics.mesh.core.rest.common.ContainerType.PUBLISHED;
import static com.gentics.mesh.search.index.node.NodeIndexUtil.getDefaultSetting;
import static com.gentics.mesh.search.index.node.NodeIndexUtil.getLanguageOverride;
import static com.gentics.mesh.util.PreparationUtil.getAttributeName;
import static com.gentics.mesh.util.PreparationUtil.prepareData;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.inject.Inject;
import javax.inject.Singleton;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.tuple.Triple;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.gentics.mesh.context.InternalActionContext;
import com.gentics.mesh.context.SimpleDataHolderContext;
import com.gentics.mesh.core.data.Bucket;
import com.gentics.mesh.core.data.HibBucketableElement;
import com.gentics.mesh.core.data.HibNodeFieldContainer;
import com.gentics.mesh.core.data.branch.HibBranch;
import com.gentics.mesh.core.data.dao.BranchDao;
import com.gentics.mesh.core.data.dao.ContentDao;
import com.gentics.mesh.core.data.dao.NodeDao;
import com.gentics.mesh.core.data.dao.ProjectDao;
import com.gentics.mesh.core.data.dao.RoleDao;
import com.gentics.mesh.core.data.dao.SchemaDao;
import com.gentics.mesh.core.data.dao.TagDao;
import com.gentics.mesh.core.data.node.HibNode;
import com.gentics.mesh.core.data.perm.InternalPermission;
import com.gentics.mesh.core.data.project.HibProject;
import com.gentics.mesh.core.data.schema.HibMicroschema;
import com.gentics.mesh.core.data.schema.HibSchemaVersion;
import com.gentics.mesh.core.data.search.Compliance;
import com.gentics.mesh.core.data.search.context.impl.GenericEntryContextImpl;
import com.gentics.mesh.core.data.search.index.IndexInfo;
import com.gentics.mesh.core.data.search.request.CreateDocumentRequest;
import com.gentics.mesh.core.data.search.request.DeleteDocumentRequest;
import com.gentics.mesh.core.data.search.request.SearchRequest;
import com.gentics.mesh.core.db.CommonTx;
import com.gentics.mesh.core.db.Database;
import com.gentics.mesh.core.db.Transactional;
import com.gentics.mesh.core.db.Tx;
import com.gentics.mesh.core.rest.common.ContainerType;
import com.gentics.mesh.core.rest.schema.SchemaModel;
import com.gentics.mesh.core.rest.schema.SchemaVersionModel;
import com.gentics.mesh.core.search.index.node.NodeContainerMappingProvider;
import com.gentics.mesh.core.search.index.node.NodeIndexHandler;
import com.gentics.mesh.etc.config.MeshOptions;
import com.gentics.mesh.handler.DataHolderContext;
import com.gentics.mesh.search.SearchProvider;
import com.gentics.mesh.search.index.BucketManager;
import com.gentics.mesh.search.index.entry.AbstractIndexHandler;
import com.gentics.mesh.search.index.metric.SyncMetersFactory;
import com.gentics.mesh.search.verticle.eventhandler.MeshHelper;
import com.gentics.mesh.tracing.BatchTracing;
import com.google.common.collect.MapDifference;
import com.google.common.collect.Maps;
import com.google.common.collect.Streams;

import io.reactivex.Completable;
import io.reactivex.Flowable;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * Handler for the node specific search index.
 * 
 * This handler can process {@link UpdateDocumentEntry} objects which may contain additional {@link GenericEntryContextImpl} information. The handler will use
 * the context information in order to determine which elements need to be stored in or removed from the index.
 * 
 * Additionally the handler may infer the scope of store actions if the context information is lacking certain information. A context which does not include the
 * target language will result in multiple store actions. Each language container will be loaded and stored. This behaviour will also be applied to branches and
 * project information.
 */
@Singleton
public class NodeIndexHandlerImpl extends AbstractIndexHandler<HibNode> implements NodeIndexHandler {

	private static final Logger log = LoggerFactory.getLogger(NodeIndexHandlerImpl.class);

	protected final NodeContainerTransformer transformer;

	protected final NodeContainerMappingProviderImpl mappingProvider;

	@Inject
	public NodeIndexHandlerImpl(SearchProvider searchProvider, Database db, MeshHelper helper, MeshOptions options, Compliance compliance,
		SyncMetersFactory syncMetersFactory, BucketManager bucketManager, NodeContainerTransformer transformer, NodeContainerMappingProviderImpl mappingProvider) {
		super(searchProvider, db, helper, options, syncMetersFactory, bucketManager, compliance);
		this.transformer = transformer;
		this.mappingProvider = mappingProvider;
	}

	@Override
	public Class<? extends HibBucketableElement> getElementClass() {
		return HibNode.class;
	}

	@Override
	public String getType() {
		return "node";
	}

	@Override
	public NodeContainerTransformer getTransformer() {
		return transformer;
	}

	@Override
	public NodeContainerMappingProvider getMappingProvider() {
		return mappingProvider;
	}

	@Override
	public long getTotalCountFromGraph() {
		return db.tx(tx -> {
			return tx.contentDao().globalCount();
		});
	}

	@Override
	public Map<String, Optional<IndexInfo>> getIndices() {
		return db.tx(tx -> {
			Map<String, Optional<IndexInfo>> indexInfo = new HashMap<>();

			// Iterate over all projects and construct the index names
			for (HibProject project : tx.projectDao().findAll()) {
				for (HibBranch branch : tx.branchDao().findAll(project)) {
					indexInfo.putAll(getIndices(project, branch).runInExistingTx(tx));
				}
			}
			return indexInfo;
		});
	}

	/**
	 * Return a map of indices for the given project and branch.
	 * 
	 * This will list all schema version, draft/published and language specific indices for the projct branch arrangement.
	 * 
	 * @param project
	 * @param branch
	 * @return
	 */
	public Transactional<Map<String, Optional<IndexInfo>>> getIndices(HibProject project, HibBranch branch) {
		return db.transactional(tx -> {
			Map<String, Optional<IndexInfo>> indexInfo = new HashMap<>();
			// Each branch specific index has also document type specific mappings
			for (HibSchemaVersion containerVersion : branch.findActiveSchemaVersions()) {
				indexInfo.putAll(getIndices(project, branch, containerVersion).runInExistingTx(tx));
			}
			return indexInfo;
		});
	}

	/**
	 * Return a transactional which produces a map that contains all indices that are needed for the given container version, project, branch arrangement.
	 * 
	 * @param project
	 * @param branch
	 * @param containerVersion
	 * @return
	 */
	public Transactional<Map<String, Optional<IndexInfo>>> getIndices(HibProject project, HibBranch branch, HibSchemaVersion containerVersion) {
		return getIndices(project, branch, containerVersion, Collections.emptyMap());
	}

	/**
	 * Variant of {@link #getIndices(Project, Branch, SchemaContainerVersion)}, which will replace the assigned microschema versions with the microschema versions of the given replacementMap, if the schema version
	 * contains micronodes.
	 * This can be used to get the index names and information for indices, if they would use other versions of microschemas (e.g. the old index names after a micronode migration has happened)
	 * @param project project
	 * @param branch branch
	 * @param containerVersion container version
	 * @param replacementMap map of microschema names to microschema version uuids (may be empty, but not null)
	 * @return transactional
	 */
	public Transactional<Map<String, Optional<IndexInfo>>> getIndices(HibProject project, HibBranch branch, HibSchemaVersion containerVersion, Map<String, String> replacementMap) {
		return db.transactional(tx -> {
			Map<String, Optional<IndexInfo>> indexInfos = new HashMap<>();
			SchemaVersionModel schema = containerVersion.getSchema();

			// Add all language specific indices (might be none)
			schema.findOverriddenSearchLanguages().forEach(language -> Stream.of(DRAFT, PUBLISHED).forEach(version -> {
				String indexName = ContentDao.composeIndexName(project.getUuid(), branch.getUuid(), containerVersion
					.getUuid(), version, language, containerVersion.getMicroschemaVersionHash(branch, replacementMap));
				log.debug("Adding index to map of known indices {" + indexName + "}");
				// Load the index mapping information for the index, if applicable
				indexInfos.put(indexName, createIndexInfo(branch, schema, language, indexName, schema.getName() + "@" + schema.getVersion()));
			}));

			// And all default indices
			Stream.of(DRAFT, PUBLISHED).forEach(version -> {
				String indexName = ContentDao.composeIndexName(project.getUuid(), branch.getUuid(), containerVersion
					.getUuid(), version, null, containerVersion.getMicroschemaVersionHash(branch, replacementMap));
				log.debug("Adding index to map of known indices {" + indexName + "}");
				// Load the index mapping information for the index, if applicable
				indexInfos.put(indexName, createIndexInfo(branch, schema, null, indexName, schema.getName() + "@" + schema.getVersion()));
			});
			return indexInfos;
		});
	}

	/**
	 * Get triples of (old index name, new index name, restriction query) for the indices in the given branch for the given schema version.
	 * These triples will be used to create reindex requests for reindexing documents from old indices to new indices after a micronode migration.
	 * <p>The old index names will be use the replacement map to replace the currently assigned microschema versions with older versions.</p>
	 * <p>The new index names will use the currently assigned microschema versions</p>
	 * <p>The restricting queries will restrict to documents, which do *not* contain micronodes of the given microschema</p>
	 * @param project project
	 * @param branch branch
	 * @param containerVersion schema version
	 * @param microschema microschema
	 * @param replacementMap replacement map
	 * @return transactional
	 */
	public Transactional<List<Triple<String, String, JsonObject>>> getReIndexTriples(HibProject project, HibBranch branch,
			HibSchemaVersion containerVersion, HibMicroschema microschema,
			Map<String, String> replacementMap) {
		return db.transactional(tx -> {
			List<Triple<String, String, JsonObject>> indexTripleList = new ArrayList<>();
			SchemaModel schema = containerVersion.getSchema();

			String oldHash = containerVersion.getMicroschemaVersionHash(branch, replacementMap);
			String newHash = containerVersion.getMicroschemaVersionHash(branch);

			if (!Objects.equals(oldHash, newHash)) {
				JsonArray mustNotArray = new JsonArray();
				JsonObject query = new JsonObject().put("bool", new JsonObject().put("must_not", mustNotArray));
				for (String field : containerVersion.getFieldsUsingMicroschema(microschema)) {
					mustNotArray.add(
							new JsonObject().put("term", new JsonObject().put("fields." + field + ".microschema.uuid",
									new JsonObject().put("value", microschema.getUuid()))));
				}

				// Add all language specific indices (might be none)
				schema.findOverriddenSearchLanguages().forEach(language -> Stream.of(DRAFT, PUBLISHED).forEach(version -> {
					String oldIndexName = ContentDao.composeIndexName(project.getUuid(), branch.getUuid(),
							containerVersion.getUuid(), version, language, oldHash);
					String newIndexName = ContentDao.composeIndexName(project.getUuid(), branch.getUuid(),
							containerVersion.getUuid(), version, language, newHash);
					indexTripleList.add(Triple.of(oldIndexName, newIndexName, query));
				}));

				// And all default indices
				Stream.of(DRAFT, PUBLISHED).forEach(version -> {
					String oldIndexName = ContentDao.composeIndexName(project.getUuid(), branch.getUuid(),
							containerVersion.getUuid(), version, null, oldHash);
					String newIndexName = ContentDao.composeIndexName(project.getUuid(), branch.getUuid(),
							containerVersion.getUuid(), version, null, newHash);
					indexTripleList.add(Triple.of(oldIndexName, newIndexName, query));
				});
			}

			return indexTripleList;
		});
	}

	/**
	 * Create the index information which contains the mapping and elasticsearch settings which are loaded from the provided schema model.
	 * 
	 * @param branch
	 *            The branch is used to select the correct schema versions
	 * @param schema
	 *            Schema to select the correct version
	 * @param language
	 *            Mappings can be language specific
	 * @param indexName
	 *            Name of the search index
	 * @param sourceInfo
	 *            Human readable name of the source of the index settings (often used for debug information)
	 * @return
	 */
	public Optional<IndexInfo> createIndexInfo(HibBranch branch, SchemaModel schema, String language, String indexName, String sourceInfo) {
		Optional<JsonObject> maybeMapping = getMappingProvider().getMapping(schema, branch, language);
		return maybeMapping.map(mapping -> {
			JsonObject settings = language == null
					? getDefaultSetting(schema.getElasticsearch())
					: getLanguageOverride(schema.getElasticsearch(), language);
			return new IndexInfo(indexName, settings, mapping, sourceInfo);
		});
	}

	@Override
	public Set<String> filterUnknownIndices(Set<String> indices) {
		Set<String> activeIndices = new HashSet<>();
		db.tx(tx -> {
			ProjectDao projectDao = tx.projectDao();
			BranchDao branchDao = tx.branchDao();
			SchemaDao schemaDao = tx.schemaDao();
			for (HibProject currentProject : projectDao.findAll()) {
				for (HibBranch branch : branchDao.findAll(currentProject)) {
					for (HibSchemaVersion version : schemaDao.findActiveSchemaVersions(branch)) {
						if (log.isDebugEnabled()) {
							log.debug("Found active schema version {}-{} in branch {}", version.getSchema().getName(), version.getVersion(),
								branch.getName());
						}

						// add all language specific indices
						version.getSchema().findOverriddenSearchLanguages()
								.forEach(language -> Stream.of(DRAFT, PUBLISHED).forEach(type -> {
									activeIndices.add(ContentDao.composeIndexName(currentProject.getUuid(),
											branch.getUuid(), version.getUuid(), type, language, version.getMicroschemaVersionHash(branch)));
								}));

						Arrays.asList(ContainerType.DRAFT, ContainerType.PUBLISHED).forEach(type -> {
							activeIndices
								.add(ContentDao.composeIndexName(currentProject.getUuid(), branch.getUuid(), version.getUuid(),
									type, null, version.getMicroschemaVersionHash(branch)));
						});
					}
				}
			}
		});

		if (log.isDebugEnabled()) {
			log.debug(
				"All indices:\n" +
					String.join("\n", indices) + "\n" +
					"Active indices: \n" +
					String.join("\n", activeIndices));
		}
		return indices.stream()
			// Only handle indices of the handler's type
			.filter(i -> i.startsWith(getType()))
			// Filter out indices which are active
			.filter(i -> !activeIndices.contains(i))
			.collect(Collectors.toSet());
	}

	@Override
	public Flowable<SearchRequest> syncIndices(Optional<Pattern> indexPattern) {
		return Flowable.defer(() -> db.tx(tx -> {
			ProjectDao projectDao = tx.projectDao();
			BranchDao branchDao = tx.branchDao();
			
			return projectDao.findAll().stream()
				.flatMap(project -> branchDao.findAll(project).stream()
					.flatMap(branch -> branch.findActiveSchemaVersions().stream()
						.filter(version -> {
							SchemaVersionModel schema = version.getSchema();
							return schema.getNoIndex() == null || !schema.getNoIndex();
						})
						.flatMap(version -> Stream.of(DRAFT, PUBLISHED)
							.map(type -> diffAndSync(project, branch, version, type, indexPattern)))))
				.collect(Collectors.collectingAndThen(Collectors.toList(), Flowable::merge));
		}));
	}

	/**
	 *
	 * @param branch
	 * @param version
	 * @param type
	 * @param bucket
	 * @param dhc
	 * @return indexName -> documentName -> NodeGraphFieldContainer
	 */
	private Map<String, Map<String, HibNodeFieldContainer>> loadVersionsFromStorage(HibBranch branch, HibSchemaVersion version, ContainerType type,
		Bucket bucket, DataHolderContext dhc) {
		CommonTx ctx = CommonTx.get();
		ContentDao contentDao = ctx.contentDao();
		String branchUuid = branch.getUuid();
		List<String> indexLanguages = version.getSchema().findOverriddenSearchLanguages().collect(Collectors.toList());

		return loadAllElements(branch, version, type, bucket, dhc)
			.stream()
			.map(HibNodeFieldContainer.class::cast)
			.collect(Collectors.groupingBy(content -> {
				String languageTag = content.getLanguageTag();
				return ContentDao.composeIndexName(
					branch.getProject().getUuid(),
					branchUuid,
					version.getUuid(),
					type,
					indexLanguages.contains(languageTag)
						? languageTag
						: null, version.getMicroschemaVersionHash(branch));
			}, Collectors.toMap(c -> contentDao.getNode(c).getUuid() + "-" + c.getLanguageTag(), Function.identity())));
	}

	/**
	 * We need to override the default method since the UUID alone is not enough to id a document in the node index. We also need to append the language.
	 * @return 
	 */
	@Override
	protected JsonArray processHits(JsonArray hits, Map<String, String> versions) {
		JsonArray lastHitSort = null;
		for (int i = 0; i < hits.size(); i++) {
			JsonObject hit = hits.getJsonObject(i);
			JsonObject source = hit.getJsonObject("_source");
			// The id contains the UUID + language
			String uuidAndLang = hit.getString("_id");
			String version = source.getString("version");
			versions.put(uuidAndLang, version);
			lastHitSort = hit.getJsonArray("sort");
		}
		return lastHitSort;
	}

	private Flowable<SearchRequest> diffAndSync(HibProject project, HibBranch branch, HibSchemaVersion version, ContainerType type, Optional<Pattern> indexPattern) {
		// if an index pattern is given, check whether any index matches the pattern
		if (indexPattern.isPresent() && !getIndexNames(project, branch, version, type).stream()
				.filter(indexName -> indexPattern.orElse(MATCH_ALL).matcher(indexName).matches()).findFirst()
				.isPresent()) {
			return Flowable.empty();
		}

		String projectName = project.getName();
		String branchName = branch.getName();
		String versionNumber = version.getVersion();
		String schemaName = version.getName();
		String typeName = type.name();
		log.info("Handling index sync on handler {} for project {}, branch {}, version {} of schema {}, type {}",
				getClass().getName(), projectName, branchName, versionNumber, schemaName, typeName);
		// Sync each bucket individually
		Flowable<Bucket> buckets = bucketManager.getBuckets(getTotalCountFromGraph());
		return Flowable.defer(() -> {
			// with tracing, each bucket gets a span (with child spans only for the first buckets of the sync, see BatchTracing)
			BatchTracing batches = new BatchTracing("Index sync bucket", "Index sync buckets", options.getTracingMaxBatchSpans(),
				options.getTracingDetailedBatches());
			return buckets.flatMap(bucket -> {
				log.debug("Handling sync of {} for project {}, branch {}, version {} of schema {}, type {}", bucket,
						projectName, branchName, versionNumber, schemaName, typeName);
				return batches.trace(diffAndSync(project, branch, version, type, bucket, indexPattern));
			}, 1).doFinally(batches::end);
		});
	}

	private Flowable<SearchRequest> diffAndSync(HibProject project, HibBranch branch, HibSchemaVersion version, ContainerType type, Bucket bucket, Optional<Pattern> indexPattern) {
		return Flowable.defer(() -> {
			return db.tx(tx -> {
				DataHolderContext dhc = new SimpleDataHolderContext();
				Map<String, Map<String, HibNodeFieldContainer>> sourceNodesPerIndex = loadVersionsFromStorage(branch, version, type, bucket, dhc);

				List<SearchRequest> requests = getIndexNames(project, branch, version, type).stream().filter(indexName -> {
					boolean match = indexPattern.orElse(MATCH_ALL).matcher(indexName).matches();
					if (!match && log.isDebugEnabled()) {
						log.debug("Index {} does not match pattern {} and will be omitted from sync", indexName,
								indexPattern);
					}
					return match;
				}).flatMap(indexName -> {
					Map<String, String> sinkVersions = loadVersionsFromIndex(indexName, bucket).blockingGet();

					log.debug("Handling index sync on handler {" + getClass().getName() + "} for bucket {" + bucket + "}");
					Map<String, HibNodeFieldContainer> sourceNodes = sourceNodesPerIndex.getOrDefault(indexName, Collections.emptyMap());

					Map<String, String> sourceVersions = sourceNodes.entrySet().stream()
							.collect(Collectors.toMap(Map.Entry::getKey, x -> generateVersion(x.getValue(), project, branch, type, dhc)));

					// 3. Diff the maps
					MapDifference<String, String> diff = Maps.difference(sourceVersions, sinkVersions);
					if (diff.areEqual()) {
						return Stream.empty();
					}
					Set<String> needInsertionInES = diff.entriesOnlyOnLeft().keySet();
					Set<String> needRemovalInES = diff.entriesOnlyOnRight().keySet();
					Set<String> needUpdateInEs = diff.entriesDiffering().keySet();

					log.debug("Pending insertions on {" + indexName + "}:" + needInsertionInES.size());
					log.debug("Pending removals on {" + indexName + "}:" + needRemovalInES.size());
					log.debug("Pending updates on {" + indexName + "}:" + needUpdateInEs.size());

					BatchTracing.addToCurrent(SYNC_INSERTS, needInsertionInES.size());
					BatchTracing.addToCurrent(SYNC_UPDATES, needUpdateInEs.size());
					BatchTracing.addToCurrent(SYNC_DELETES, needRemovalInES.size());

					meters.getInsertMeter().addPending(needInsertionInES.size());
					meters.getDeleteMeter().addPending(needRemovalInES.size());
					meters.getUpdateMeter().addPending(needUpdateInEs.size());

					Stream<CreateDocumentRequest> toInsert = needInsertionInES.stream().map(uuid -> {
						JsonObject doc = getTransformer().toDocument(sourceNodes.get(uuid), project, branch, type, dhc);
						return helper.createDocumentRequest(indexName, uuid, doc, compliance, meters.getInsertMeter()::synced);
					});

					Stream<CreateDocumentRequest> toUpdate = needUpdateInEs.stream().map(uuid -> {
						JsonObject doc = getTransformer().toDocument(sourceNodes.get(uuid), project, branch, type, dhc);
						return helper.createDocumentRequest(indexName, uuid, doc, compliance, meters.getUpdateMeter()::synced);
					});

					Stream<DeleteDocumentRequest> toDelete = needRemovalInES.stream().map(uuid -> {
						return helper.deleteDocumentRequest(indexName, uuid, compliance, meters.getDeleteMeter()::synced);
					});

					return Streams.concat(toInsert, toUpdate, toDelete);
				}).collect(Collectors.toList());

				return Flowable.fromIterable(requests);
			});
		});
	}

	private List<String> getIndexNames(HibProject project, HibBranch branch, HibSchemaVersion version, ContainerType type) {
		Stream<String> languageIndices = version.getSchema().findOverriddenSearchLanguages()
			.map(lang -> ContentDao.composeIndexName(
				project.getUuid(),
				branch.getUuid(),
				version.getUuid(),
				type,
				lang,
				version.getMicroschemaVersionHash(branch)));
		Stream<String> defaultIndex = Stream.of(ContentDao.composeIndexName(
			project.getUuid(),
			branch.getUuid(),
			version.getUuid(),
			type,
			null,
			version.getMicroschemaVersionHash(branch)));
		return Stream.concat(languageIndices, defaultIndex)
			.collect(Collectors.toList());
	}

	/**
	 * Return all content indices that should be selected for the given request (which is scoped to a project) and type.
	 * 
	 * @param ac
	 * @param type
	 * @return
	 */
	public Set<String> getIndicesForSearch(InternalActionContext ac, ContainerType type) {
		return db.tx(tx -> {
			HibProject project = tx.getProject(ac);
			if (project != null) {
				HibBranch branch = tx.getBranch(ac);
				return Collections.singleton(ContentDao.composeIndexPattern(
					project.getUuid(),
					branch.getUuid(),
					type));
			} else {
				return Collections.singleton(ContentDao.composeIndexPattern(type));
			}
		});
	}

	@Override
	public Set<String> getIndicesForSearch(InternalActionContext ac) {
		return getIndicesForSearch(ac, ContainerType.forVersion(ac.getVersioningParameters().getVersion()));
	}

	@Override
	public InternalPermission getReadPermission(InternalActionContext ac) {
		switch (ContainerType.forVersion(ac.getVersioningParameters().getVersion())) {
		case PUBLISHED:
			return InternalPermission.READ_PUBLISHED_PERM;
		default:
			return InternalPermission.READ_PERM;
		}
	}

	/**
	 * Validate the schema by creating an index template.
	 * 
	 * @param schema
	 */
	public Completable validate(SchemaModel schema) {
		return Flowable.defer(() -> {
			schema.validate();
			return Flowable.fromIterable(schema.findOverriddenSearchLanguages()::iterator);
		}).map(language -> createDummyIndexInfo(schema, language))
			.startWith(createDummyIndexInfo(schema, null))
			.flatMapCompletable(ii -> ii.map(searchProvider::validateCreateViaTemplate).orElse(Completable.complete()));
	}

	/**
	 * Construct the full index settings using the provided schema and language as a source.
	 *
	 * @param schema
	 * @return
	 */
	public Optional<JsonObject> createIndexSettings(SchemaModel schema) {
		return createIndexSettings(schema, null);
	}

	/**
	 * Construct the full index settings using the provided schema and language as a source.
	 *
	 * @param schema
	 * @return
	 */
	public Optional<JsonObject> createIndexSettings(SchemaModel schema, String language) {
		return createDummyIndexInfo(schema, language).map(searchProvider::createIndexSettings);
	}

	private Optional<IndexInfo> createDummyIndexInfo(SchemaModel schema, String language) {
		String indexName = language != null
			? "validationDummy-" + language
			: "validationDummy";
		return createIndexInfo(null, schema, language, indexName, schema.getName());
	}

	/**
	 * Generate the version for the container that should be transformed.
	 * 
	 * @param container
	 * @param project
	 * @param branch
	 * @param type
	 * @param dhc
	 * @return
	 */
	public String generateVersion(HibNodeFieldContainer container, HibProject project, HibBranch branch, ContainerType type, DataHolderContext dhc) {
		return getTransformer().generateVersion(container, project, branch, type, dhc);
	}

	@Override
	public Function<String, HibNode> elementLoader() {
		return uuid -> CommonTx.get().nodeDao().findByUuidGlobal(uuid);
	}

	@Override
	public Function<Collection<String>, Stream<Pair<String, HibNode>>> elementsLoader() {
		return (uuids) -> CommonTx.get().nodeDao().findByUuidGlobal(uuids).stream().map(node -> Pair.of(node.getUuid(), node));
	}	

	@Override
	public Collection<? extends HibNode> loadAllElements(Bucket bucket, DataHolderContext dc) {
		return CommonTx.get().nodeDao().findAllGlobal(bucket).toList();
	}

	/**
	 * Load elements from the bucket
	 * @param branch branch
	 * @param schemaVersion schema version
	 * @param type container type
	 * @param bucket bucket
	 * @param dhc data holder context
	 * @return list of containers
	 */
	public List<? extends HibNodeFieldContainer> loadAllElements(HibBranch branch, HibSchemaVersion schemaVersion,
			ContainerType type, Bucket bucket, DataHolderContext dhc) {
		SchemaDao schemaDao = Tx.get().schemaDao();
		ContentDao contentDao = Tx.get().contentDao();
		TagDao tagDao = Tx.get().tagDao();
		RoleDao roleDao = Tx.get().roleDao();
		NodeDao nodeDao = Tx.get().nodeDao();

		// get the containers in the bucket
		List<HibNodeFieldContainer> containersInBucket = new ArrayList<>(schemaDao
			.getFieldContainers(schemaVersion, branch.getUuid(), bucket, Optional.of(type))
			.toList());

		// prepare nodes for parents
		prepareData(containersInBucket, dhc, "container", "nodes", list -> {
			return contentDao.getNodes(list).collect(Collectors.toMap(Pair::getLeft, Pair::getRight));
		});

		if (dhc != null) {
			Map<HibNodeFieldContainer, HibNode> nodesMap = dhc.get(getAttributeName("container", "nodes"));
			Collection<HibNode> nodes = new HashSet<>(nodesMap.values());

			// prepare tags for nodes
			prepareData(nodes, dhc, "node", "tags", list -> {
				return tagDao.getTags(list, branch);
			});

			// prepare permissions for nodes
			prepareData(nodes, dhc, "node", "read_permissions",
					elements -> roleDao.getRoleUuidsForPerm(elements, InternalPermission.READ_PERM));
			if (type == PUBLISHED) {
				prepareData(nodes, dhc, "node", "read_published_permissions",
						elements -> roleDao.getRoleUuidsForPerm(elements, InternalPermission.READ_PUBLISHED_PERM));
			}

			// prepare parents for nodes
			String branchUuid = branch.getUuid();
			prepareData(nodes, dhc, "node", "parents", elements -> nodeDao.getParentNodes(elements, branchUuid));
		}


		return containersInBucket;
	}

	@Override
	public boolean isDefinitionDataDependent() {
		// We depend on the project.
		return true;
	}
}
