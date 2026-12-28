package org.springaicommunity.acp.harness.test;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.client.AcpHarnessSessionBusyException;
import org.springaicommunity.acp.harness.config.OnUnsupported;
import org.springaicommunity.acp.harness.config.OptionResolution.Mechanism;
import org.springaicommunity.acp.harness.config.UnsupportedAcpHarnessOptionException;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime.PortableOption;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The model, mode and provider a session ends up with, and what a turn's own options do
 * to it.
 */
class NegotiationWireTests extends WireTestSupport {

	@Test
	void namesTheModelTheAgentIsActuallySetToEvenWhenNothingAskedForOne() {
		// An application that never set spring.ai.acp.harness.model is the common case,
		// and a metric
		// tagged
		// "unknown" for all of them would be no use. The agent advertises what it is set
		// to; that
		// is the honest answer, and it is not the same as what was requested.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.select("model", "model", "gpt-5.4-mini", "gpt-5.4-mini", "gpt-6-astra")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {

			assertThat(client.openSession("s").advertised().select("model", "model")).isNotNull()
				.extracting(AcpSchema.SessionConfigSelect::currentValue)
				.isEqualTo("gpt-5.4-mini");
		}
	}

	@Test
	void recoversTheConfigOptionsThatNewSessionResponseDrops() {
		// The SDK's NewSessionResponse models sessionId, modes and models and ignores the
		// rest, so
		// this field is dropped before a client could read it. Without it the resolver
		// cannot tell a
		// model the agent has from one it does not.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().select("model", "model", "a", "a", "b").build();
				AcpHarnessClient client = connect(agent, settings().model("b").build())) {

			client.prompt().session("s").user("hi").call();

			assertThat(client.session("s")).isNotNull()
				.satisfies(session -> assertThat(session.advertised().configOptions()).hasSize(1));
			assertThat(agent.configSets()).containsExactly(Map.of("configId", "model", "value", "b"));
		}
	}

	@Test
	void anAgentThatAcceptsAnythingStillCannotGetAnUnknownModelPastTheResolver() {
		// The goose 1.51 behavior that makes "set it and see" unworkable.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.select("model", "model", "a", "a")
			.acceptsUnknownValues(true)
			.build(); AcpHarnessClient client = connect(agent, settings().model("made-up").build())) {

			client.prompt().session("s").user("hi").call();

			assertThat(agent.configSets()).isEmpty();
			assertThat(client.session("s")).isNotNull()
				.satisfies(session -> assertThat(session.configuration().of(PortableOption.MODEL).mechanism())
					.isEqualTo(Mechanism.UNSUPPORTED));
		}
	}

	@Test
	void onUnsupportedFailStopsTheTurnBeforeItStarts() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().select("model", "model", "a", "a").build();
				AcpHarnessClient client = connect(agent,
						settings().model("made-up").onUnsupported(OnUnsupported.FAIL).build())) {

			assertThatThrownBy(() -> client.prompt("hi").call())
				.isInstanceOf(UnsupportedAcpHarnessOptionException.class);
			assertThat(agent.prompts()).isZero();
		}
	}

	@Test
	void aModelOfferedOnlyInTheLegacyModelsStateIsUnsupported() {
		// session/set_model never became stable ACP, and acp-core 0.80.0 cannot send it.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().models("a", "b").build();
				AcpHarnessClient client = connect(agent,
						settings().model("b").onUnsupported(OnUnsupported.FAIL).build())) {

			assertThatThrownBy(() -> client.prompt("hi").call())
				.isInstanceOf(UnsupportedAcpHarnessOptionException.class);
			assertThat(agent.methods()).doesNotContain("session/set_model");
			assertThat(agent.prompts()).isZero();
		}
	}

	@Test
	void setModeIsUsedWhenTheAgentOffersModesButNoModeOption() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().modes("auto", "plan").build();
				AcpHarnessClient client = connect(agent, settings().mode("plan").build())) {

			client.prompt().session("s").user("hi").call();

			assertThat(agent.methods()).contains("session/set_mode");
			assertThat(client.session("s")).isNotNull()
				.satisfies(session -> assertThat(session.configuration().of(PortableOption.MODE).mechanism())
					.isEqualTo(Mechanism.SESSION_MODE));
		}
	}

	@Test
	void providersSetIsUsedWhenTheAgentAdvertisesTheCapability() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().providers("openai").build();
				AcpHarnessClient client = connect(agent, settings().provider("openai").build())) {

			client.prompt().session("s").user("hi").call();

			assertThat(agent.providerSets()).hasSize(1);
			assertThat(client.session("s")).isNotNull()
				.satisfies(session -> assertThat(session.configuration().of(PortableOption.PROVIDER).mechanism())
					.isEqualTo(Mechanism.PROVIDERS_SET));
		}
	}

	@Test
	void aProviderIsNotAttemptedOverTheWireWhenTheAgentDoesNotAdvertiseIt() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, settings().provider("openai").build())) {

			client.prompt().session("s").user("hi").call();

			assertThat(agent.methods()).doesNotContain("providers/set").doesNotContain("providers/list");
		}
	}

	@Test
	void aTurnRefusedAsBusyLeavesTheRunningTurnsOptionsAlone() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.select("mode", "mode", "auto", "auto", "plan")
			.promptDelay(Duration.ofSeconds(30))
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {
			client.openSession("s");
			reactor.core.Disposable running = client.prompt().session("s").user("one").stream().events().subscribe();
			Awaits.until(() -> agent.prompts() == 1, LIMIT);

			assertThatThrownBy(() -> client.prompt()
				.session("s")
				.user("two")
				.options(options -> options.mode("plan"))
				.waitIfBusy(Duration.ZERO)
				.call()).isInstanceOf(AcpHarnessSessionBusyException.class);

			assertThat(agent.configSets()).isEmpty();
			running.dispose();
		}
	}

	@Test
	void openingASessionMidTurnLeavesTheRunningTurnsOptionsAlone() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.select("mode", "mode", "auto", "auto", "plan")
			.promptDelay(Duration.ofSeconds(30))
			.build(); AcpHarnessClient client = connect(agent, settings().mode("auto").build())) {
			reactor.core.Disposable running = client.prompt()
				.session("s")
				.user("one")
				.options(options -> options.mode("plan"))
				.stream()
				.events()
				.subscribe();
			Awaits.until(() -> agent.prompts() == 1, LIMIT);

			client.openSession("s");

			assertThat(agent.configSets()).containsExactly(Map.of("configId", "mode", "value", "plan"));
			running.dispose();
		}
	}

	@Test
	void aTurnsOwnOptionsEndWithIt() {
		var mode = org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime.PortableOption.MODE;
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().select("mode", "mode", "auto", "auto", "plan").build();
				AcpHarnessClient client = connect(agent, settings().build())) {

			client.prompt().session("s").user("one").options(options -> options.mode("plan")).call();
			assertThat(client.session("s").configuration().applied(mode)).isEqualTo("plan");
			client.prompt().session("s").user("two").call();
			client.prompt().session("s").user("three").call();

			assertThat(agent.configSets()).containsExactly(Map.of("configId", "mode", "value", "plan"),
					Map.of("configId", "mode", "value", "auto"));
			assertThat(client.session("s").configuration().applied(mode)).isNull();
		}
	}

	@Test
	void aForkOfASessionWithATurnsOptionsGoesBackToTheClientsOwn() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("fork", "delete")
			.select("mode", "mode", "auto", "auto", "plan")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {
			client.prompt().session("s").user("one").options(options -> options.mode("plan")).call();

			client.sessions().fork("s", "copy");

			assertThat(agent.configSets()).last().isEqualTo(Map.of("configId", "mode", "value", "auto"));
		}
	}

}
