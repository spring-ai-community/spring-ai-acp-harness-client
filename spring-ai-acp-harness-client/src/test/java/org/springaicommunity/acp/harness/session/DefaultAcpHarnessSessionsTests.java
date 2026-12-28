package org.springaicommunity.acp.harness.session;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.mcp.McpAccess;
import org.springaicommunity.acp.harness.protocol.SessionOperation;

import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Capability gating, pagination, and the rule that binding a name is not the same as
 * opening one.
 */
class DefaultAcpHarnessSessionsTests {

	@TempDir
	Path workspace;

	private final AcpAsyncClient acp = mock(AcpAsyncClient.class);

	private final SessionRegistry registry = new SessionRegistry();

	private DefaultAcpHarnessSessions sessions(AcpSchema.AgentCapabilities capabilities) {
		return sessions(capabilities, session -> {
		});
	}

	private DefaultAcpHarnessSessions sessions(AcpSchema.AgentCapabilities capabilities,
			Consumer<DefaultAcpHarnessSession> configure) {
		AcpHarnessSettings settings = AcpHarnessSettings.builder("fake", workspace).build();
		SessionLifecycle lifecycle = new SessionLifecycle(acp, "fake", settings, capabilities, registry,
				new McpAccess(null, settings.timeout()), SessionLifecycle.McpFailures.UNKNOWN,
				(session, effective) -> configure.accept(session));
		return new DefaultAcpHarnessSessions(acp, "fake", settings, registry, lifecycle);
	}

	private static AcpSchema.AgentCapabilities capabilities(boolean load, AcpSchema.SessionCapabilities session) {
		return new AcpSchema.AgentCapabilities(load, session, null, null, null, null, null);
	}

	private static AcpSchema.SessionCapabilities all() {
		// ACP signals support by the member being present; the value itself carries no
		// meaning.
		return new AcpSchema.SessionCapabilities(Boolean.TRUE, Boolean.TRUE, Boolean.TRUE, Boolean.TRUE, null, null);
	}

	@Test
	@DisplayName("an operation the agent never advertised is refused by name, not on the wire")
	void refusesUnsupportedOperations() {
		AcpHarnessSessions none = sessions(capabilities(false, null));

		assertThat(none.supports(SessionOperation.LIST)).isFalse();
		assertThatThrownBy(none::list).isInstanceOf(UnsupportedAcpHarnessOperationException.class)
			.hasMessageContaining("session/list");
		verify(acp, never()).listSessions(any());
	}

	@Test
	@DisplayName("capabilities are read member by member, since presence is the signal")
	void readsCapabilitiesIndividually() {
		AcpHarnessSessions partial = sessions(
				capabilities(true, new AcpSchema.SessionCapabilities(Boolean.TRUE, null, null, null, null, null)));

		assertThat(partial.supports(SessionOperation.LIST)).isTrue();
		assertThat(partial.supports(SessionOperation.LOAD)).isTrue();
		assertThat(partial.supports(SessionOperation.CLOSE)).isFalse();
		assertThat(partial.supports(SessionOperation.RESUME)).isFalse();
		assertThat(partial.supports(SessionOperation.DELETE)).isFalse();
	}

	@Test
	@DisplayName("listing follows the cursor to the end and hands back one list")
	void followsPagination() {
		when(acp.listSessions(any())).thenReturn(
				Mono.just(new AcpSchema.ListSessionsResponse(List.of(info("a")), "next", null)),
				Mono.just(new AcpSchema.ListSessionsResponse(List.of(info("b")), null, null)));

		List<StoredSession> found = sessions(capabilities(false, all())).list();

		assertThat(found).extracting(StoredSession::sessionId).containsExactly("a", "b");
	}

	@Test
	@DisplayName("an unparseable updatedAt costs that field, not the listing")
	void toleratesABadTimestamp() {
		when(acp.listSessions(any())).thenReturn(Mono.just(new AcpSchema.ListSessionsResponse(
				List.of(new AcpSchema.SessionInfo("a", workspace.toString(), "title", "yesterday", null, null)))));

		StoredSession found = sessions(capabilities(false, all())).list().get(0);

		assertThat(found.updatedAt()).isNull();
		assertThat(found.title()).isEqualTo("title");
	}

	@Test
	@DisplayName("loading binds a name to an existing session")
	void loadBindsAName() {
		when(acp.loadSession(any())).thenReturn(Mono.just(new AcpSchema.LoadSessionResponse(null, null)));

		AcpHarnessSession bound = sessions(capabilities(true, all())).load("review", "sid-7");

		assertThat(bound.name()).isEqualTo("review");
		assertThat(bound.sessionId()).isEqualTo("sid-7");
		assertThat(registry.find("review")).isNotNull();
	}

	@Test
	@DisplayName("a failed load leaves no name pointing at a session this client never attached to")
	void failedLoadUnbinds() {
		when(acp.loadSession(any())).thenReturn(Mono.error(new IllegalStateException("no such session")));

		assertThatThrownBy(() -> sessions(capabilities(true, all())).load("review", "sid-7"))
			.isInstanceOf(RuntimeException.class);

		assertThat(registry.find("review")).isNull();
	}

	@Test
	@DisplayName("binding a name that is already open is a mistake, not a silent rebinding")
	void refusesToRebindAnOpenName() {
		when(acp.loadSession(any())).thenReturn(Mono.just(new AcpSchema.LoadSessionResponse(null, null)));
		AcpHarnessSessions open = sessions(capabilities(true, all()));
		open.load("review", "sid-7");

		assertThatThrownBy(() -> open.load("review", "sid-8")).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("already open");
	}

	@Test
	@DisplayName("deleting a session also forgets any local name for it")
	void deleteForgetsTheName() {
		when(acp.loadSession(any())).thenReturn(Mono.just(new AcpSchema.LoadSessionResponse(null, null)));
		when(acp.deleteSession(any())).thenReturn(Mono.just(new AcpSchema.DeleteSessionResponse()));
		AcpHarnessSessions open = sessions(capabilities(true, all()));
		open.load("review", "sid-7");

		open.delete("sid-7");

		assertThat(registry.find("review")).isNull();
	}

	@Test
	@DisplayName("closing a name always works locally, even when the agent has no session/close")
	void closeWithoutTheCapability() {
		registry.adopt("review", "sid-7");
		AcpHarnessSessions open = sessions(capabilities(false, null));

		open.close("review");

		assertThat(registry.find("review")).isNull();
		verify(acp, never()).closeSession(any());
	}

	@Test
	@DisplayName("closing a name tells the agent when it can be told")
	void closeWithTheCapability() {
		registry.adopt("review", "sid-7");
		when(acp.closeSession(any())).thenReturn(Mono.just(new AcpSchema.CloseSessionResponse()));

		sessions(capabilities(false, all())).close("review");

		verify(acp).closeSession(any());
	}

	private DefaultAcpHarnessSessions forking(Consumer<DefaultAcpHarnessSession> configure) {
		return sessions(
				capabilities(false,
						new AcpSchema.SessionCapabilities(null, Boolean.TRUE, null, Boolean.TRUE, null, Boolean.TRUE)),
				configure);
	}

	private void forksAs(String sessionId) {
		when(acp.forkSession(any())).thenReturn(Mono.just(new AcpSchema.ForkSessionResponse(sessionId, null)));
	}

	@Test
	@DisplayName("an agent without session/fork is not asked")
	void refusesToForkWithoutSupport() {
		registry.adopt("review", "sid-7");
		AcpHarnessSessions plain = sessions(capabilities(true, all()));

		assertThat(plain.supports(SessionOperation.FORK)).isFalse();
		assertThatThrownBy(() -> plain.fork("review", "question"))
			.isInstanceOf(UnsupportedAcpHarnessOperationException.class)
			.hasMessageContaining("session/fork");
		verify(acp, never()).forkSession(any());
	}

	@Test
	@DisplayName("a fork is a session of its own, with the id the agent issued")
	void forkBindsANewSession() {
		registry.adopt("review", "sid-7");
		forksAs("sid-8");
		List<String> configured = new ArrayList<>();

		AcpHarnessSession fork = forking(session -> configured.add(session.name())).fork("review", "question");

		assertThat(fork.sessionId()).isEqualTo("sid-8");
		assertThat(registry.find("question")).isSameAs(fork);
		assertThat(registry.find("review")).isNotNull();
		assertThat(configured).containsExactly("question");
	}

	@Test
	@DisplayName("a session can be forked while a turn is running in it")
	void forksABusySession() throws Exception {
		assertThat(registry.adopt("review", "sid-7").tryBeginTurn(Duration.ZERO)).isTrue();
		forksAs("sid-8");

		AcpHarnessSession fork = forking(session -> {
		}).fork("review", "question");

		assertThat(registry.find(fork.name()).tryBeginTurn(Duration.ZERO)).isTrue();
	}

	@Test
	@DisplayName("someone else's session cannot be forked, and a fork belongs to its source's principal")
	void forkKeepsToThePrincipal() {
		SessionPrincipal alice = SessionPrincipal.of("alice");
		registry.adopt("review", "sid-7", alice, null);
		forksAs("sid-8");
		AcpHarnessSessions sessions = forking(session -> {
		});

		assertThatThrownBy(() -> sessions.fork("review", "question", SessionPrincipal.of("bob")))
			.isInstanceOf(SessionOwnershipException.class);
		assertThatThrownBy(() -> sessions.fork("review", "question")).isInstanceOf(SessionOwnershipException.class);
		verify(acp, never()).forkSession(any());

		assertThat(sessions.fork("review", "question", alice).principal()).isEqualTo(alice);
	}

	@Test
	@DisplayName("a source that is not open, or a name that is, costs no fork")
	void forkChecksBothNamesFirst() {
		registry.adopt("review", "sid-7");
		registry.adopt("question", "sid-9");
		AcpHarnessSessions sessions = forking(session -> {
		});

		assertThatThrownBy(() -> sessions.fork("missing", "other")).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("missing");
		assertThatThrownBy(() -> sessions.fork("review", "question")).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("already open");
		verify(acp, never()).forkSession(any());
	}

	@Test
	@DisplayName("a fork that cannot be configured is deleted, never closed")
	void failedForkIsDeleted() {
		registry.adopt("review", "sid-7");
		forksAs("sid-8");
		when(acp.deleteSession(any())).thenReturn(Mono.just(new AcpSchema.DeleteSessionResponse()));
		AcpHarnessSessions sessions = forking(session -> {
			throw new IllegalStateException("no such model");
		});

		assertThatThrownBy(() -> sessions.fork("review", "question")).hasMessage("no such model");

		assertThat(registry.find("question")).isNull();
		assertThat(registry.find("review")).isNotNull();
		verify(acp).deleteSession(new AcpSchema.DeleteSessionRequest("sid-8"));
		verify(acp, never()).closeSession(any());
	}

	private AcpSchema.SessionInfo info(String id) {
		return new AcpSchema.SessionInfo(id, workspace.toString());
	}

}
