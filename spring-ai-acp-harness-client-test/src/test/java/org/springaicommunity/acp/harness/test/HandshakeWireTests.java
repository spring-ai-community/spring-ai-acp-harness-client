package org.springaicommunity.acp.harness.test;

import org.junit.jupiter.api.Test;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.client.AcpHarnessClientException;
import org.springaicommunity.acp.harness.client.AcpHarnessClientFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Connecting: the protocol version, signing in, and who the agent says it is.
 */
class HandshakeWireTests extends WireTestSupport {

	/**
	 * A runtime whose adapter names an auth method, the way the Codex adapter does for a
	 * key.
	 */
	private AcpHarnessClient connectSigningInWith(ScriptedAcpAgent agent, String method) {
		ScriptedRuntime runtime = new ScriptedRuntime() {
			@Override
			public String authMethod(AcpHarnessSettings settings) {
				return method;
			}
		};
		return AcpHarnessClientFactory.connect(runtime, settings().build(), agent.transport());
	}

	@Test
	void reportsTheVersionTheConversationIsReallyIn() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, settings().build())) {
			assertThat(client.protocolVersion()).isEqualTo(org.springaicommunity.acp.harness.protocol.AcpProtocol.V1);
		}
	}

	@Test
	void clampsAnAgentThatEchoesBackAVersionNobodyOffered() {
		// goose 1.51 answers whatever it is given, so the response's own number is not
		// evidence of
		// anything. A mock of AcpAsyncClient cannot demonstrate this; a wire agent can.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().echoesProtocolVersion(true).build();
				AcpHarnessClient client = connect(agent,
						settings().protocol(org.springaicommunity.acp.harness.protocol.ProtocolSettings.of(1))
							.build())) {
			assertThat(client.protocolVersion()).isEqualTo(1);
		}
	}

	@Test
	void refusesToRunATurnAgainstAnAgentClaimingAVersionThisLibraryCannotSpeak() {
		// The feature flag's honest failure: offering v2 finds out what an agent claims,
		// and an
		// agent that claims it is refused rather than misread, because acp-core decodes
		// v1 shapes.
		ScriptedAcpAgent agent = ScriptedAcpAgent.builder().echoesProtocolVersion(true).build();

		assertThatThrownBy(() -> connect(agent,
				settings()
					.protocol(org.springaicommunity.acp.harness.protocol.ProtocolSettings
						.of(org.springaicommunity.acp.harness.protocol.AcpProtocol.DRAFT_V2))
					.build()))
			.isInstanceOf(org.springaicommunity.acp.harness.protocol.UnsupportedProtocolVersionException.class)
			.hasMessageContaining("negotiated ACP v2");
		agent.close();
	}

	@Test
	void anAgentThatNegotiatesDownIsTakenAtItsWord() {
		// The case the ACP announcement says will be common for a long time: offer the
		// draft, get v1.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent,
						settings()
							.protocol(org.springaicommunity.acp.harness.protocol.ProtocolSettings
								.of(org.springaicommunity.acp.harness.protocol.AcpProtocol.DRAFT_V2))
							.build())) {
			assertThat(client.protocolVersion()).isEqualTo(1);
		}
	}

	@Test
	void signsInWithTheMethodTheAdapterNamedBeforeAnySessionIsOpened() {
		// codex-acp 1.12 refuses session/new with the key already on its environment
		// until
		// authenticate names api-key; nothing on the wire says so until a session is
		// asked for.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().authMethods("api-key", "chat-gpt").build();
				AcpHarnessClient client = connectSigningInWith(agent, "api-key")) {
			client.openSession("s");

			assertThat(agent.authentications()).containsExactly("api-key");
			assertThat(agent.methods()).containsSubsequence("initialize", "authenticate", "session/new");
		}
	}

	@Test
	void sendsNoAuthenticateWhenTheAdapterNamesNoMethod() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, settings().build())) {
			client.openSession("s");

			assertThat(agent.methods()).doesNotContain("authenticate");
		}
	}

	@Test
	void aMethodTheAgentDoesNotOfferIsNotSent() {
		// The agent may be signed in another way; if it is not, its own refusal says so.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connectSigningInWith(agent, "api-key")) {
			client.openSession("s");

			assertThat(agent.authentications()).isEmpty();
		}
	}

	@Test
	void refusedCredentialsFailTheConnectionRatherThanEverySession() {
		ScriptedAcpAgent agent = ScriptedAcpAgent.builder().authMethods("api-key").refusesAuthentication(true).build();

		assertThatThrownBy(() -> connectSigningInWith(agent, "api-key"))
			.isInstanceOf(org.springaicommunity.acp.harness.client.AcpHarnessClientException.class)
			.hasMessageContaining("refused authentication with 'api-key'");
		agent.close();
	}

	@Test
	void theAgentsOwnVersionSurvivesTheHandshake() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().agentInfo("pretend", "9.9.9").build();
				AcpHarnessClient client = connect(agent, settings().build())) {

			assertThat(client.harnessInfo()).isNotNull().hasToString("pretend 9.9.9");
		}
	}

}
