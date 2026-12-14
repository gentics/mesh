package com.gentics.mesh.search.index;

import static io.netty.handler.codec.http.HttpResponseStatus.BAD_REQUEST;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.gentics.mesh.core.rest.error.GenericRestException;

import io.vertx.core.json.JsonObject;

/**
 * Test for {@link AbstractSearchHandler#checkRawSearchRequest(JsonObject)} (SUP-20499).
 */
public class RawSearchRequestCheckTest {

	@Test
	public void testAllowedRequestPasses() {
		AbstractSearchHandler.checkRawSearchRequest(new JsonObject("{"
			+ "\"query\":{\"match_all\":{}},\"from\":0,\"size\":10,\"sort\":[\"uuid\"],\"_source\":[\"uuid\"],"
			+ "\"highlight\":{\"fields\":{\"fields.content\":{}}},\"post_filter\":{\"term\":{\"language\":\"en\"}},"
			+ "\"aggs\":{\"t\":{\"terms\":{\"field\":\"uuid\",\"min_doc_count\":1},"
			+ "\"aggs\":{\"d\":{\"top_hits\":{\"size\":1}}}}},"
			+ "\"aggregations\":{\"h\":{\"histogram\":{\"field\":\"created\",\"interval\":1,\"min_doc_count\":0}}}"
			+ "}"));
	}

	@Test
	public void testEmptyRequestPasses() {
		AbstractSearchHandler.checkRawSearchRequest(new JsonObject());
	}

	@Test
	public void testTopLevelKeysNotOnAllowlistAreRejected() {
		assertRejected("{\"suggest\":{\"s\":{\"text\":\"a\",\"term\":{\"field\":\"uuid\"}}}}", "suggest");
		assertRejected("{\"knn\":{\"field\":\"v\",\"query_vector\":[1],\"k\":1,\"num_candidates\":1}}", "knn");
		assertRejected("{\"query\":{\"match_all\":{}},\"retriever\":{}}", "retriever");
	}

	@Test
	public void testGlobalAggregationIsRejected() {
		assertRejected("{\"aggs\":{\"g\":{\"global\":{},\"aggs\":{\"d\":{\"top_hits\":{}}}}}}", "aggs.g.global");
		assertRejected("{\"aggregations\":{\"g\":{\"global\":{}}}}", "aggregations.g.global");
	}

	@Test
	public void testSignificantTermsAggregationsAreRejectedAtAnyDepth() {
		assertRejected("{\"aggs\":{\"s\":{\"significant_terms\":{\"field\":\"uuid\"}}}}", "aggs.s.significant_terms");
		assertRejected("{\"aggs\":{\"t\":{\"terms\":{\"field\":\"uuid\"},\"aggregations\":{\"s\":{\"significant_text\":{\"field\":\"x\"}}}}}}",
			"aggs.t.aggregations.s.significant_text");
	}

	@Test
	public void testMinDocCountZeroIsRejectedForTermsAggregations() {
		assertRejected("{\"aggs\":{\"t\":{\"terms\":{\"field\":\"uuid\",\"min_doc_count\":0}}}}", "aggs.t.terms.min_doc_count");
		assertRejected("{\"aggs\":{\"t\":{\"multi_terms\":{\"terms\":[],\"min_doc_count\":\"0\"}}}}", "aggs.t.multi_terms.min_doc_count");
		assertRejected("{\"aggs\":{\"f\":{\"filter\":{\"match_all\":{}},\"aggs\":{\"t\":{\"terms\":{\"field\":\"uuid\",\"min_doc_count\":0.0}}}}}}",
			"aggs.f.aggs.t.terms.min_doc_count");
	}

	private static void assertRejected(String request, String expectedElement) {
		try {
			AbstractSearchHandler.checkRawSearchRequest(new JsonObject(request));
			fail("Request should have been rejected: " + request);
		} catch (GenericRestException e) {
			assertEquals(BAD_REQUEST, e.getStatus());
			assertEquals("search_error_raw_element_not_allowed", e.getI18nKey());
			assertArrayEquals(new String[] { expectedElement }, e.getI18nParameters());
		}
	}
}
