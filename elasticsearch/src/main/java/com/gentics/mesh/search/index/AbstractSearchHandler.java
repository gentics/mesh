package com.gentics.mesh.search.index;

import static com.gentics.mesh.core.rest.error.Errors.error;
import static com.gentics.mesh.search.impl.ElasticsearchErrorHelper.mapError;
import static com.gentics.mesh.search.impl.ElasticsearchErrorHelper.mapToMeshError;
import static io.netty.handler.codec.http.HttpResponseStatus.BAD_REQUEST;
import static io.netty.handler.codec.http.HttpResponseStatus.INTERNAL_SERVER_ERROR;
import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static io.netty.handler.codec.http.HttpResponseStatus.SERVICE_UNAVAILABLE;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.gentics.elasticsearch.client.ElasticsearchClient;
import com.gentics.elasticsearch.client.HttpErrorException;
import com.gentics.elasticsearch.client.okhttp.RequestBuilder;
import com.gentics.mesh.context.InternalActionContext;
import com.gentics.mesh.core.action.DAOActions;
import com.gentics.mesh.core.data.HibCoreElement;
import com.gentics.mesh.core.data.page.Page;
import com.gentics.mesh.core.data.page.impl.PageImpl;
import com.gentics.mesh.core.data.perm.InternalPermission;
import com.gentics.mesh.core.data.role.HibRole;
import com.gentics.mesh.core.data.search.Compliance;
import com.gentics.mesh.core.data.search.IndexHandler;
import com.gentics.mesh.core.data.user.HibUser;
import com.gentics.mesh.core.db.Database;
import com.gentics.mesh.core.rest.common.ListResponse;
import com.gentics.mesh.core.rest.common.PagingMetaInfo;
import com.gentics.mesh.core.rest.common.RestModel;
import com.gentics.mesh.core.rest.error.GenericRestException;
import com.gentics.mesh.error.InvalidArgumentException;
import com.gentics.mesh.error.MeshConfigurationException;
import com.gentics.mesh.etc.config.MeshOptions;
import com.gentics.mesh.json.JsonUtil;
import com.gentics.mesh.json.MeshJsonException;
import com.gentics.mesh.parameter.PagingParameters;
import com.gentics.mesh.search.DevNullSearchProvider;
import com.gentics.mesh.search.SearchHandler;
import com.gentics.mesh.search.SearchProvider;
import com.gentics.mesh.search.TrackingSearchProviderImpl;
import com.gentics.mesh.util.SearchWaitUtil;

import io.netty.handler.codec.http.HttpResponseStatus;
import io.reactivex.Observable;
import io.reactivex.Single;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * Abstract implementation for a mesh search handler.
 *
 * @param <T>
 */
public abstract class AbstractSearchHandler<T extends HibCoreElement<RM>, RM extends RestModel> implements SearchHandler<T, RM> {

	private static final Logger log = LoggerFactory.getLogger(AbstractSearchHandler.class);

	protected final Database db;
	protected final SearchProvider searchProvider;
	protected final MeshOptions options;
	protected final IndexHandler<T> indexHandler;
	protected final Compliance compliance;
	protected final DAOActions<T, RM> actions;

	protected final SearchWaitUtil waitUtil;

	/**
	 * Top level keys of a raw search request which non-admin users may use. All of them only operate on the documents matched by the "query", which
	 * carries the role permission filter. Every other key (e.g. "suggest" or "knn", which are evaluated independently of the query) is rejected.
	 */
	static final Set<String> RAW_SEARCH_ALLOWED_KEYS = Set.of("query", "from", "size", "sort", "_source", "fields", "stored_fields",
		"docvalue_fields", "script_fields", "highlight", "post_filter", "aggs", "aggregations", "track_total_hits", "track_scores", "min_score",
		"search_after", "timeout", "terminate_after", "explain", "version", "seq_no_primary_term", "collapse", "rescore", "indices_boost",
		"runtime_mappings", "profile");

	/**
	 * Aggregation types which use documents outside of the query: "global" ignores the query, the significant terms aggregations use the whole
	 * index as background set.
	 */
	static final Set<String> RAW_SEARCH_FORBIDDEN_AGGREGATIONS = Set.of("global", "significant_terms", "significant_text");

	/**
	 * Aggregation types which return terms of documents outside of the query when "min_doc_count" is 0.
	 */
	static final Set<String> RAW_SEARCH_MIN_DOC_COUNT_AGGREGATIONS = Set.of("terms", "multi_terms");

	public static final long DEFAULT_SEARCH_PER_PAGE = 10;

	/**
	 * Create a new search handler.
	 * 
	 * @param db
	 * @param searchProvider
	 * @param options
	 * @param indexHandler
	 */
	public AbstractSearchHandler(Database db, SearchProvider searchProvider, MeshOptions options, Compliance compliance, IndexHandler<T> indexHandler,
		DAOActions<T, RM> actions, SearchWaitUtil waitUtil) {
		this.db = db;
		this.searchProvider = searchProvider;
		this.options = options;
		this.indexHandler = indexHandler;
		this.compliance = compliance;
		this.actions = actions;
		this.waitUtil = waitUtil;
	}

	/**
	 * Prepare the initial search query and inject the values we need to check role permissions.
	 * 
	 * @param ac
	 * @param searchQuery
	 * @param filterLanguage
	 * @return
	 */
	protected JsonObject prepareSearchQuery(InternalActionContext ac, String searchQuery, boolean filterLanguage) {
		try {
			JsonObject userJson = new JsonObject(searchQuery);

			JsonArray filter = new JsonArray();
			db.tx(tx -> {
				HibUser user = ac.getUser();
				if (!user.isAdmin()) {
					JsonArray roleUuids = new JsonArray();
					for (HibRole role : tx.userDao().getRoles(ac.getUser())) {
						roleUuids.add(role.getUuid());
					}
					filter.add(new JsonObject().put("terms", new JsonObject().put("_roleUuids", roleUuids)));
				}
			});

			JsonObject newQuery = new JsonObject().put("bool", new JsonObject().put("filter", filter));

			// Wrap the original query in a nested bool query in order check the role perms
			JsonObject originalQuery = userJson.getJsonObject("query");
			if (originalQuery != null) {
				newQuery.getJsonObject("bool").put("must", originalQuery);
			}
			userJson.put("query", newQuery);

			// Add language filter
			if (filterLanguage) {
				List<String> requestedLanguageTags = db.tx(() -> ac.getNodeParameters().getLanguageList(options));
				if (requestedLanguageTags != null && !requestedLanguageTags.isEmpty()) {
					JsonArray termsFilter = userJson.getJsonObject("query").getJsonObject("bool").getJsonArray("filter");
					termsFilter.add(new JsonObject().put("terms", new JsonObject().put("language", new JsonArray(requestedLanguageTags))));
				}
			}

			return userJson;
		} catch (Exception e) {
			throw new GenericRestException(BAD_REQUEST, "search_query_not_parsable", e);
		}
	}

	/**
	 * Check that a raw search request of a non-admin user only contains elements which are restricted by the query (and therefore by the role
	 * permission filter).
	 *
	 * @param request
	 *            parsed raw search request
	 * @throws GenericRestException
	 *             400 naming the first element which is not allowed
	 */
	static void checkRawSearchRequest(JsonObject request) {
		for (String key : request.fieldNames()) {
			if (!RAW_SEARCH_ALLOWED_KEYS.contains(key)) {
				throw error(BAD_REQUEST, "search_error_raw_element_not_allowed", key);
			}
		}
		checkRawSearchAggregations(request, "");
	}

	private static void checkRawSearchAggregations(JsonObject container, String path) {
		for (String aggsKey : List.of("aggs", "aggregations")) {
			if (!(container.getValue(aggsKey) instanceof JsonObject aggs)) {
				continue;
			}
			for (Map.Entry<String, Object> aggregation : aggs) {
				if (!(aggregation.getValue() instanceof JsonObject definition)) {
					continue;
				}
				String aggregationPath = path + aggsKey + "." + aggregation.getKey();
				for (String type : definition.fieldNames()) {
					if (RAW_SEARCH_FORBIDDEN_AGGREGATIONS.contains(type)) {
						throw error(BAD_REQUEST, "search_error_raw_element_not_allowed", aggregationPath + "." + type);
					}
					if (RAW_SEARCH_MIN_DOC_COUNT_AGGREGATIONS.contains(type) && definition.getValue(type) instanceof JsonObject settings
						&& isZero(settings.getValue("min_doc_count"))) {
						throw error(BAD_REQUEST, "search_error_raw_element_not_allowed", aggregationPath + "." + type + ".min_doc_count");
					}
				}
				checkRawSearchAggregations(definition, aggregationPath + ".");
			}
		}
	}

	private static boolean isZero(Object value) {
		if (value == null) {
			return false;
		}
		try {
			return new BigDecimal(value.toString().trim()).signum() == 0;
		} catch (NumberFormatException e) {
			return false;
		}
	}

	@Override
	public void rawQuery(InternalActionContext ac) {
		if (searchProvider instanceof DevNullSearchProvider || searchProvider instanceof TrackingSearchProviderImpl) {
			ac.fail(error(SERVICE_UNAVAILABLE, "search_error_no_elasticsearch_configured"));
			return;
		}
		// The role permission filter is only added to the "query" (see prepareSearchQuery), so non-admin users (including the anonymous user) must
		// not use request elements which are evaluated independently of the query. This check must happen before the reactive chain, which maps
		// all errors to 500.
		if (!db.tx(() -> ac.getUser().isAdmin())) {
			JsonObject request = null;
			try {
				request = new JsonObject(ac.getBodyAsString());
			} catch (RuntimeException e) {
				// Unparsable requests are left to the existing handling below
			}
			if (request != null) {
				try {
					checkRawSearchRequest(request);
				} catch (GenericRestException e) {
					ac.fail(e);
					return;
				}
			}
		}

		waitUtil.awaitSync(ac).andThen(Single.defer(() -> {
			ElasticsearchClient<JsonObject> client = searchProvider.getClient();
			String searchQuery = ac.getBodyAsString();
			if (log.isDebugEnabled()) {
				log.debug("Invoking search with query {" + searchQuery + "}");
			}
			Set<String> indices = indexHandler.getIndicesForSearch(ac);

			// Modify the query and add permission checks
			JsonObject request = prepareSearchQuery(ac, searchQuery, false);
			if (log.isDebugEnabled()) {
				log.debug("Using parsed query {" + request.encodePrettily() + "}");
			}

			JsonObject queryOption = new JsonObject();
			queryOption.put("index",
				StringUtils.join(indices.stream().map(i -> searchProvider.installationPrefix() + i).toArray(String[]::new), ","));
			queryOption.put("search_type", "dfs_query_then_fetch");
			log.debug("Using options {" + queryOption.encodePrettily() + "}");

			RequestBuilder<JsonObject> requestBuilder = client.multiSearch(queryOption, request);
			return requestBuilder.async();
		})).subscribe(response -> {
			// JsonObject firstResponse = response.getJsonArray("responses").getJsonObject(0);
			// Directly relay the response to the requester without converting it.
			ac.send(JsonUtil.toJson(response, ac.isMinify(options.getHttpServerOptions())), OK);
		}, error -> {
			if (error instanceof HttpErrorException) {
				HttpErrorException he = (HttpErrorException) error;
				log.error("Error at: " + error.toString());
				log.error("Search query failed", error);
				try {
					String body = he.getBody();
					if (StringUtils.isNotBlank(body)) {
					ac.send(he.getBody(), HttpResponseStatus.BAD_REQUEST);
					} else {
						ac.send(HttpResponseStatus.BAD_REQUEST);
					}
				} catch (Exception e1) {
					log.error("Error while converting es error to response", e1);
					ac.fail(error(INTERNAL_SERVER_ERROR, "error_internal", e1));
				}
			} else if (error instanceof TimeoutException) {
				ac.fail(error(INTERNAL_SERVER_ERROR, "search_error_timeout"));
			} else {
				log.error("Error while handling raw query", error);
				ac.fail(error(INTERNAL_SERVER_ERROR, "search_error_query"));
			}
		});

	}

	@Override
	public <RL extends ListResponse<RM>> void query(InternalActionContext ac, Function<String, T> elementLoader, Class<RL> classOfRL,
		boolean filterLanguage)
		throws InstantiationException, IllegalAccessException, InvalidArgumentException, MeshJsonException, MeshConfigurationException {
		if (searchProvider instanceof DevNullSearchProvider || searchProvider instanceof TrackingSearchProviderImpl) {
			ac.fail(error(SERVICE_UNAVAILABLE, "search_error_no_elasticsearch_configured"));
			return;
		}

		PagingParameters pagingInfo = ac.getPagingParameters();
		if (pagingInfo.getPage() < 1) {
			throw new InvalidArgumentException("The page must always be positive");
		}
		Long perPage = pagingInfo.getPerPage();
		if (perPage != null && perPage < 0) {
			throw new InvalidArgumentException("The pageSize must always be zero or greater than zero");
		}

		RL listResponse = classOfRL.newInstance();

		waitUtil.awaitSync(ac).andThen(Single.defer(() -> {
			ElasticsearchClient<JsonObject> client = searchProvider.getClient();
			String searchQuery = ac.getBodyAsString();
			if (log.isDebugEnabled()) {
				log.debug("Invoking search with query {" + searchQuery + "} for {" + classOfRL.getName() + "}");
			}

			Set<String> indices = indexHandler.getIndicesForSearch(ac);

			// Add permission checks to the query
			JsonObject request = prepareSearchQuery(ac, searchQuery, filterLanguage);

			// Add paging to query. Internally we start with page 0
			applyPagingParams(request, pagingInfo);

			if (log.isDebugEnabled()) {
				log.debug("Using parsed query {" + request.encodePrettily() + "}");
			}

			JsonObject queryOption = new JsonObject();
			queryOption.put("index",
				StringUtils.join(indices.stream().map(i -> searchProvider.installationPrefix() + i).toArray(String[]::new), ","));
			queryOption.put("search_type", "dfs_query_then_fetch");
			log.debug("Using options {" + queryOption.encodePrettily() + "}");

			RequestBuilder<JsonObject> requestBuilder = client.multiSearch(queryOption, request);
			return requestBuilder.async();
		})).flatMapObservable(response -> {
			JsonArray responses = response.getJsonArray("responses");
			JsonObject firstResponse = responses.getJsonObject(0);

			// Process the nested error
			JsonObject errorInfo = firstResponse.getJsonObject("error");
			if (errorInfo != null) {
				return Observable.error(mapError(errorInfo));
			}

			JsonObject hitsInfo = firstResponse.getJsonObject("hits");
			JsonArray hits = hitsInfo.getJsonArray("hits");

			List<RM> list = new ArrayList<>();
			db.tx(tx -> {
				for (int i = 0; i < hits.size(); i++) {
					JsonObject hit = hits.getJsonObject(i);
					String id = hit.getString("_id");
					int pos = id.indexOf("-");

					String language = pos > 0 ? id.substring(pos + 1) : null;
					String uuid = pos > 0 ? id.substring(0, pos) : id;

					// Locate the node
					T element = elementLoader.apply(uuid);
					if (element == null) {
						log.warn("Object could not be found for uuid {" + uuid + "}. The element will be omitted.");
						// Reduce the total count
						long total = extractTotalCount(hitsInfo);
						compliance.putTotal(hitsInfo, total - 1);
					} else {
						list.add(actions.transformToRestSync(tx, element, ac, 0, language));
					}
				}
				return list;
			});

			// Set meta information to the rest response
			listResponse.setMetainfo(extractMetaInfo(hitsInfo, pagingInfo));

			return Observable.fromIterable(list);
		}).onErrorResumeNext(error -> {
			return Observable.error(mapToMeshError(error));
		}).collect(() -> listResponse.getData(), (x, y) -> {
			x.add(y);
		}).subscribe(list -> {
			ac.send(listResponse.toJson(ac.isMinify(options.getHttpServerOptions())), OK);
		}, error -> {
			log.error("Error while processing search response items", error);
			ac.fail(error);
		});
	}

	/**
	 * Add the paging parameters to the request.
	 * 
	 * @param request
	 * @param pagingInfo
	 */
	protected void applyPagingParams(JsonObject request, PagingParameters pagingInfo) {
		long page = pagingInfo.getPage() - 1;
		Long perPage = Optional.ofNullable(pagingInfo.getPerPage()).orElse(DEFAULT_SEARCH_PER_PAGE);
		long low = page * perPage;
		request.put("from", low);
		request.put("size", perPage);
	}

	/**
	 * Extract the total count and hit count from the info object and return the populated paging object. < *
	 * 
	 * @param info
	 * @param pagingInfo
	 * @return
	 */
	protected PagingMetaInfo extractMetaInfo(JsonObject info, PagingParameters pagingInfo) {
		PagingMetaInfo metaInfo = new PagingMetaInfo();

		long total = extractTotalCount(info);
		metaInfo.setTotalCount(total);
		int totalPages = 0;
		Long perPage = Optional.ofNullable(pagingInfo.getPerPage()).orElse(DEFAULT_SEARCH_PER_PAGE);
		if (perPage != 0) {
			totalPages = (int) Math.ceil(total / (double) perPage);
		}
		// Cap totalpages to 1
		totalPages = totalPages == 0 ? 1 : totalPages;

		metaInfo.setCurrentPage(pagingInfo.getPage());
		metaInfo.setPageCount(totalPages);
		metaInfo.setPerPage(perPage);
		return metaInfo;
	}

	protected long extractTotalCount(JsonObject info) {
		return compliance.getTotal(info);
	}

	@SuppressWarnings("unchecked")
	@Override
	public Page<? extends T> query(InternalActionContext ac, String query, PagingParameters pagingInfo, InternalPermission... permissions)
		throws MeshConfigurationException, InterruptedException, ExecutionException, TimeoutException {
		ElasticsearchClient<JsonObject> client = searchProvider.getClient();
		if (log.isDebugEnabled()) {
			log.debug("Invoking search with query {" + query + "} for {" + indexHandler.getElementClass().getName() + "}");
		}

		Set<String> indices = indexHandler.getIndicesForSearch(ac);

		// Add permission checks to the query
		JsonObject queryJson = prepareSearchQuery(ac, query, false);

		// Add paging to query
		applyPagingParams(queryJson, pagingInfo);

		if (log.isDebugEnabled()) {
			log.debug("Using parsed query {" + queryJson.encodePrettily() + "}");
		}

		JsonObject queryOption = new JsonObject();
		queryOption.put("index", StringUtils.join(indices.stream().map(i -> searchProvider.installationPrefix() + i).toArray(String[]::new), ","));
		queryOption.put("search_type", "dfs_query_then_fetch");
		log.debug("Using options {" + queryOption.encodePrettily() + "}");

		// Prepare the request
		RequestBuilder<JsonObject> requestBuilder = client.multiSearch(queryOption, queryJson);
		Single<Page<? extends T>> result = requestBuilder.async()
			.map(response -> {
				JsonArray responses = response.getJsonArray("responses");
				JsonObject firstResponse = responses.getJsonObject(0);

				// Process the nested error
				JsonObject errorInfo = firstResponse.getJsonObject("error");
				if (errorInfo != null) {
					throw mapError(errorInfo);
				}

				return db.tx(() -> {
					List<T> elementList = new ArrayList<>();
					JsonObject hitsInfo = firstResponse.getJsonObject("hits");
					JsonArray hits = hitsInfo.getJsonArray("hits");
					PagingMetaInfo info = extractMetaInfo(hitsInfo, pagingInfo);
					AtomicLong totalCount = new AtomicLong(info.getTotalCount());
					List<String> uuids = hits.stream().map(hit -> {
						JsonObject val;
						if (hit instanceof Map) {
					      val = new JsonObject((Map<String,Object>) hit);
					    } else {
					    	val = (JsonObject) hit;
					    }
						String id = val.getString("_id");
						int pos = id.indexOf("-");

						return pos > 0 ? id.substring(0, pos) : id;
					}).collect(Collectors.toList());
					Map<String, T> uuidEntityMap = indexHandler.elementsLoader().apply(uuids).collect(Collectors.toMap(Pair::getKey, Pair::getValue));
					uuids.stream().map(uuidEntityMap::get).peek(o -> {
						if (o == null) {
							totalCount.decrementAndGet();
						}
					}).filter(Objects::nonNull).forEach(elementList::add);
					return new PageImpl<>(elementList, totalCount.get(), pagingInfo.getPage(), info.getPageCount(), pagingInfo.getPerPage());
				});
			});

		// TODO make this configurable
		return result.timeout(30, TimeUnit.SECONDS)
			.onErrorResumeNext(error -> {
				log.error("Search query failed", error);
				if (error instanceof GenericRestException) {
					return Single.error(error);
				}
				return Single.error(mapToMeshError(error));
			}).blockingGet();
	}

	public IndexHandler<T> getIndexHandler() {
		return indexHandler;
	}

}
