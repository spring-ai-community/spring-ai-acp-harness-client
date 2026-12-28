package org.springaicommunity.acp.harness.test;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.config.OnUnsupported;
import org.springaicommunity.acp.harness.config.UnsupportedAcpHarnessOptionException;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime.PortableOption;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.session.AcpHarnessSessions;
import org.springaicommunity.acp.harness.session.StoredSession;
import org.springaicommunity.acp.harness.session.UnsupportedAcpHarnessOperationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Listing, loading, resuming, forking and deleting the sessions an agent keeps.
 */
class SessionOperationsWireTests extends WireTestSupport {

	@Test
	void aForksOwnModeIsAppliedBeforeItsFirstPromptAndNotToItsSource() {
		var mode = org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime.PortableOption.MODE;
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("fork", "delete")
			.select("mode", "mode", "auto", "auto", "approve")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {
			var source = client.openSession("review");
			var restricted = org.springaicommunity.acp.harness.config.AcpHarnessOptions.builder()
				.mode("approve")
				.build();

			var fork = client.sessions().fork("review", "question", null, restricted);

			assertThat(fork.configuration().applied(mode)).isEqualTo("approve");
			assertThat(source.configuration().applied(mode)).isNull();
			assertThat(agent.prompts()).isZero();

			client.prompt().session("question").options(restricted).user("why?").call();
			assertThat(agent.configSets()).hasSize(1);

			var impossible = org.springaicommunity.acp.harness.config.AcpHarnessOptions.builder()
				.mode("made-up")
				.build();
			var unrestricted = client.sessions().fork("review", "other", null, impossible);
			assertThat(unrestricted.configuration().applied(mode)).isNull();
		}
	}

	@Test
	void anAgentThatAdvertisesNoSessionOperationsIsRefusedByNameRatherThanOnTheWire() {
		// Every one of these is optional in ACP and the three real runtimes implement
		// different
		// subsets, so "not here" has to be a typed answer rather than a JSON-RPC error
		// code.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, settings().build())) {

			AcpHarnessSessions sessions = client.sessions();

			assertThat(sessions.supports(AcpHarnessSessions.Operation.LIST)).isFalse();
			assertThatThrownBy(sessions::list).isInstanceOf(UnsupportedAcpHarnessOperationException.class);
			assertThatThrownBy(() -> sessions.load("a", "sid-1"))
				.isInstanceOf(UnsupportedAcpHarnessOperationException.class);
			assertThatThrownBy(() -> sessions.delete("sid-1"))
				.isInstanceOf(UnsupportedAcpHarnessOperationException.class);
			assertThat(agent.methods()).doesNotContain("session/list", "session/load", "session/delete");
		}
	}

	@Test
	void listingFollowsTheAgentsCursorToTheEnd() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("list")
			.storedSessions("sid-1", "sid-2", "sid-3")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {

			assertThat(client.sessions().list()).extracting(StoredSession::sessionId)
				.containsExactly("sid-1", "sid-2", "sid-3");
			assertThat(client.sessions().supports(AcpHarnessSessions.Operation.LIST)).isTrue();
		}
	}

	/**
	 * {@code LoadSessionResponse} drops {@code configOptions} exactly as
	 * {@code NewSessionResponse} does, and with one extra difficulty: the response does
	 * not name its session, so there is nothing to key the recovered options on. A loaded
	 * session that can still negotiate its model is the proof that the claim-immediately
	 * arrangement works.
	 */
	@Test
	void aLoadedSessionStillNegotiatesItsModel() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("load", "list")
			.storedSessions("sid-1")
			.select("model", "model", "a", "a", "b")
			.build(); AcpHarnessClient client = connect(agent, settings().model("b").build())) {

			client.sessions().load("restored", "sid-1");

			assertThat(agent.loaded()).containsExactly("sid-1");
			assertThat(client.session("restored")).isNotNull()
				.extracting(session -> session.configuration().of(PortableOption.MODEL).applied())
				.isEqualTo("b");
			assertThat(agent.configSets()).contains(Map.of("configId", "model", "value", "b"));
		}
	}

	@Test
	void aLoadedSessionThatCannotBeConfiguredIsClosedOnTheAgent() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("load", "close")
			.storedSessions("sid-1")
			.select("model", "model", "a", "a")
			.build();
				AcpHarnessClient client = connect(agent,
						settings().model("made-up").onUnsupported(OnUnsupported.FAIL).build())) {

			assertThatThrownBy(() -> client.sessions().load("restored", "sid-1"))
				.isInstanceOf(UnsupportedAcpHarnessOptionException.class);

			assertThat(agent.loaded()).containsExactly("sid-1");
			assertThat(client.session("restored")).isNull();
			assertThat(agent.methods()).contains("session/close");
		}
	}

	@Test
	void aResumedSessionThatCannotBeConfiguredIsClosedOnTheAgent() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("resume", "close")
			.storedSessions("sid-1")
			.select("model", "model", "a", "a")
			.build();
				AcpHarnessClient client = connect(agent,
						settings().model("made-up").onUnsupported(OnUnsupported.FAIL).build())) {

			assertThatThrownBy(() -> client.sessions().resume("restored", "sid-1"))
				.isInstanceOf(UnsupportedAcpHarnessOptionException.class);

			assertThat(client.session("restored")).isNull();
			assertThat(agent.methods()).contains("session/resume", "session/close");
		}
	}

	/** Nothing was attached, so there is nothing on the agent to close. */
	@Test
	void aLoadTheAgentRefusesSendsNoClose() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("load", "close")
			.storedSessions("sid-1")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {

			assertThatThrownBy(() -> client.sessions().load("restored", "sid-2")).isInstanceOf(RuntimeException.class);

			assertThat(client.session("restored")).isNull();
			assertThat(agent.methods()).doesNotContain("session/close");
		}
	}

	@Test
	void aResumedSessionIsBoundWithoutReplayingHistory() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("resume")
			.storedSessions("sid-1")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {

			assertThat(client.sessions().resume("restored", "sid-1").sessionId()).isEqualTo("sid-1");
			assertThat(agent.methods()).contains("session/resume").doesNotContain("session/load");
		}
	}

	@Test
	void deletingRemovesTheSessionFromTheAgentAndTheNameFromTheClient() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("load", "delete", "list")
			.storedSessions("sid-1", "sid-2")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {
			client.sessions().load("restored", "sid-1");

			client.sessions().delete("sid-1");

			assertThat(agent.storedSessions()).containsExactly("sid-2");
			assertThat(client.session("restored")).isNull();
		}
	}

}
