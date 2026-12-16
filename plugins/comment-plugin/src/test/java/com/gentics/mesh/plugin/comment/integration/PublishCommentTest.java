package com.gentics.mesh.plugin.comment.integration;

import static com.gentics.mesh.plugin.comment.TestCommentClient.User.ANONYMOUS;
import static com.gentics.mesh.plugin.comment.TestCommentClient.User.EDITOR;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.BeforeClass;
import org.junit.Test;

import com.gentics.mesh.core.rest.node.PublishStatusModel;
import com.gentics.mesh.parameter.impl.PublishParametersImpl;
import com.gentics.mesh.plugin.comment.model.Comment;

/**
 * Tests for the publish/unpublish routes of comments: only users with PUBLISH permission on the commented node may use
 * them, and only for comment nodes.
 */
public class PublishCommentTest extends AbstractLocalIntegrationTest {

	@BeforeClass
	public static void createProject() throws Exception {
		initMesh("anonymousApprovalNoFieldsRequired");
	}

	@Test
	public void testAnonymousCannotUnpublishComment() {
		Comment comment = client.addComment("test");
		publishComments();
		assertTrue(isPublished(comment.getUuid()));

		assertStatusCode(403, client.unpublishComment(comment.getUuid()));
		assertTrue(isPublished(comment.getUuid()));
	}

	@Test
	public void testAnonymousCannotPublishComment() {
		Comment comment = client.addComment("test");
		publishComments();
		server.client().takeNodeOffline(project.getName(), comment.getUuid()).blockingAwait();
		assertFalse(isPublished(comment.getUuid()));

		assertStatusCode(403, client.publishComment(comment.getUuid()));
		assertFalse(isPublished(comment.getUuid()));
	}

	@Test
	public void testAnonymousCannotUnpublishOtherNode() {
		server.client().publishNode(project.getName(), publicNode.getUuid()).blockingAwait();
		assertTrue(isPublished(publicNode.getUuid()));

		assertStatusCode(404, client.unpublishComment(publicNode.getUuid()));
		assertTrue(isPublished(publicNode.getUuid()));
	}

	@Test
	public void testEditorCanUnpublishAndPublishComment() {
		Comment comment = client.addComment("test");
		publishComments();
		assertTrue(isPublished(comment.getUuid()));

		client.setUser(EDITOR);
		assertStatusCode(204, client.unpublishComment(comment.getUuid()));
		assertFalse(isPublished(comment.getUuid()));

		assertStatusCode(204, client.publishComment(comment.getUuid()));
		assertTrue(isPublished(comment.getUuid()));
		client.setUser(ANONYMOUS);
	}

	@Test
	public void testEditorCannotPublishOtherNode() {
		assertFalse(isPublished(playground.getUuid()));

		client.setUser(EDITOR);
		assertStatusCode(404, client.publishComment(playground.getUuid()));
		assertFalse(isPublished(playground.getUuid()));
		client.setUser(ANONYMOUS);
	}

	/**
	 * Publish the comment folder with all sections and comments, so that single comments can be taken offline and
	 * published again.
	 */
	private void publishComments() {
		server.client().publishNode(project.getName(), commentFolder.getUuid(), new PublishParametersImpl().setRecursive(true))
			.blockingAwait();
	}

	private boolean isPublished(String nodeUuid) {
		return server.client().getNodePublishStatus(project.getName(), nodeUuid).blockingGet()
			.getAvailableLanguages().values().stream().anyMatch(PublishStatusModel::isPublished);
	}
}
