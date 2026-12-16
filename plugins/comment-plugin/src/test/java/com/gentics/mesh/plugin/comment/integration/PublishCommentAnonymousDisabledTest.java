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
 * Publish/unpublish of comments with anonymous access disabled in Mesh.
 */
public class PublishCommentAnonymousDisabledTest extends AbstractLocalIntegrationTest {

	static {
		// runs before the class rule in the superclass starts Mesh
		server.getMeshOptions().getAuthenticationOptions().setEnableAnonymousAccess(false);
	}

	@BeforeClass
	public static void createProject() throws Exception {
		initMesh("anonymousNoApproval");
	}

	@Test
	public void testAnonymousAccessIsDisabled() {
		assertFalse(server.getMeshOptions().getAuthenticationOptions().isEnableAnonymousAccess());
		// creating a comment without credentials must be rejected by Mesh already
		assertStatusCode(401, client.addCommentResponse("test"));
	}

	@Test
	public void testUnauthenticatedCannotUnpublishComment() {
		Comment comment = createCommentAsEditor();
		publishComments();
		assertTrue(isPublished(comment.getUuid()));

		client.setUser(ANONYMOUS);
		assertStatusCode(401, client.unpublishComment(comment.getUuid()));
		assertTrue(isPublished(comment.getUuid()));
	}

	@Test
	public void testUnauthenticatedCannotPublishComment() {
		Comment comment = createCommentAsEditor();
		publishComments();
		server.client().takeNodeOffline(project.getName(), comment.getUuid()).blockingAwait();
		assertFalse(isPublished(comment.getUuid()));

		client.setUser(ANONYMOUS);
		assertStatusCode(401, client.publishComment(comment.getUuid()));
		assertFalse(isPublished(comment.getUuid()));
	}

	@Test
	public void testUnauthenticatedCannotUnpublishOtherNode() {
		server.client().publishNode(project.getName(), publicNode.getUuid()).blockingAwait();
		assertTrue(isPublished(publicNode.getUuid()));

		client.setUser(ANONYMOUS);
		assertStatusCode(401, client.unpublishComment(publicNode.getUuid()));
		assertTrue(isPublished(publicNode.getUuid()));
	}

	@Test
	public void testEditorCanUnpublishAndPublishComment() {
		Comment comment = createCommentAsEditor();
		publishComments();
		assertTrue(isPublished(comment.getUuid()));

		assertStatusCode(204, client.unpublishComment(comment.getUuid()));
		assertFalse(isPublished(comment.getUuid()));
		assertStatusCode(204, client.publishComment(comment.getUuid()));
		assertTrue(isPublished(comment.getUuid()));
		client.setUser(ANONYMOUS);
	}

	private Comment createCommentAsEditor() {
		client.setUser(EDITOR);
		return client.addComment("test");
	}

	private void publishComments() {
		server.client().publishNode(project.getName(), commentFolder.getUuid(), new PublishParametersImpl().setRecursive(true))
			.blockingAwait();
	}

	private boolean isPublished(String nodeUuid) {
		return server.client().getNodePublishStatus(project.getName(), nodeUuid).blockingGet()
			.getAvailableLanguages().values().stream().anyMatch(PublishStatusModel::isPublished);
	}
}
