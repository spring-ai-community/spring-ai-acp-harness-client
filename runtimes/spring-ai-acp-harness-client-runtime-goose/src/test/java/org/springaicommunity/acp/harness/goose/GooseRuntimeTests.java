package org.springaicommunity.acp.harness.goose;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.acp.harness.session.AcpHarnessSessions;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.ProviderSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessLaunchSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime.PortableOption;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import static org.assertj.core.api.Assertions.assertThat;

class GooseRuntimeTests {

	@TempDir
	Path workspace;

	private final GooseRuntime runtime = new GooseRuntime("goose");

	private AcpHarnessSettings.Builder settings() {
		return AcpHarnessSettings.builder(GooseRuntime.ID, workspace);
	}

	@Test
	void launchesInAcpModeWithServerSideDefaults() {
		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime.launch(settings().build());

		assertThat(spec.command()).isEqualTo("goose");
		assertThat(spec.args()).containsExactly("acp");
		assertThat(spec.env()).containsEntry("GOOSE_DISABLE_KEYRING", "1")
			.containsEntry("GOOSE_TELEMETRY_ENABLED", "false");
	}

	@Test
	void aConfiguredCommandWinsOverTheExecutableTheRuntimeWasGiven() {
		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime
			.launch(settings().runtimeOptions(Map.of("command", "/opt/goose/bin/goose")).build());

		assertThat(spec.command()).isEqualTo("/opt/goose/bin/goose");
		assertThat(spec.args()).containsExactly("acp");
	}

	@Test
	void aConfiguredCommandIsAlsoWhatTheServedTransportStarts() {
		AcpHarnessSettings settings = settings()
			.runtimeOptions(Map.of("command", "/opt/goose/bin/goose", "serve", Map.of("transport", "websocket")))
			.build();

		AcpHarnessLaunchSpec.WebSocket spec = (AcpHarnessLaunchSpec.WebSocket) runtime.launch(settings);

		assertThat(spec.process().command()).isEqualTo("/opt/goose/bin/goose");
	}

	@Test
	void buildinsBecomeRepeatedWithBuiltinArguments() {
		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime
			.launch(settings().runtimeOptions(Map.of("builtins", "developer,todo")).build());

		assertThat(spec.args()).containsExactly("acp", "--with-builtin", "developer", "--with-builtin", "todo");
	}

	@Test
	void buildinsCanAlsoBeWrittenAsAList() {
		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime
			.launch(settings().runtimeOptions(Map.of("builtins", List.of("developer"))).build());

		assertThat(spec.args()).containsExactly("acp", "--with-builtin", "developer");
	}

	@Test
	void goosesOwnNameForAnOpenAiEndpointIsUsed() {
		// Goose reads OPENAI_HOST, not the OPENAI_BASE_URL the derivation rule would
		// produce, and it
		// appends the version segment itself.
		ProviderSpec provider = new ProviderSpec("acme-ai", "openai", URI.create("https://ai.example.com/v1"), "sk-x",
				Map.of());
		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime
			.launch(settings().provider(provider).build());

		assertThat(spec.env()).containsEntry("OPENAI_HOST", "https://ai.example.com")
			.containsEntry("OPENAI_API_KEY", "sk-x")
			.doesNotContainKey("OPENAI_BASE_URL");
	}

	@Test
	void anEndpointPublishedUnderAPathKeepsThatPath() {
		// A gateway that gives every endpoint its own prefix, which is the shape that
		// made the
		// single-variable mapping wrong: the prefix has to survive into OPENAI_HOST.
		ProviderSpec provider = new ProviderSpec("acme-ai", "openai",
				URI.create("https://gateway.example.com/team-x/openai"), "sk-x", Map.of());
		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime
			.launch(settings().provider(provider).build());

		assertThat(spec.env()).containsEntry("OPENAI_HOST", "https://gateway.example.com/team-x/openai");
	}

	@Test
	void theRouteIsLeftToGooseSoAModelThatWantsTheResponsesApiGetsIt() {
		// Measured: from one prefixed OPENAI_HOST, goose sent gpt-5.6-terra to
		// /v1/responses and
		// deepseek to /v1/chat/completions. Pinning OPENAI_BASE_PATH would take that
		// choice away and
		// cost every reasoning model its reasoning items.
		ProviderSpec provider = new ProviderSpec("acme-ai", "openai",
				URI.create("https://gateway.example.com/team-x/openai"), "sk-x", Map.of());

		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime
			.launch(settings().provider(provider).build());

		assertThat(spec.env()).doesNotContainKey("OPENAI_BASE_PATH");
	}

	@Test
	void anApplicationThatMustPinTheDialectStillCan() {
		ProviderSpec provider = new ProviderSpec("acme-ai", "openai", URI.create("https://ai.example.com/v1"), "sk-x",
				Map.of());
		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime.launch(settings().provider(provider)
			.runtimeOptions(Map.of("env.OPENAI_BASE_PATH", "v1/chat/completions"))
			.build());

		assertThat(spec.env()).containsEntry("OPENAI_BASE_PATH", "v1/chat/completions");
	}

	@Test
	void anEndpointOfTheApplicationsOwnNamesItsProviderAndModelAtLaunch() {
		ProviderSpec provider = new ProviderSpec("acme-ai", "openai", URI.create("https://ai.example.com/v1"), "sk-x",
				Map.of());
		AcpHarnessSettings settings = settings().provider(provider).model("acme/llm-1").build();
		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime.launch(settings);

		assertThat(spec.env()).containsEntry("GOOSE_PROVIDER", "openai").containsEntry("GOOSE_MODEL", "acme/llm-1");
		assertThat(runtime.appliedOutOfBand(PortableOption.MODEL, settings)).isTrue();
	}

	@Test
	void aVendorTheAgentAlreadyKnowsLeavesTheModelToTheWire() {
		// Nothing carried out of band, because the protocol can do it and report what
		// happened.
		AcpHarnessSettings settings = settings().provider(new ProviderSpec("openai", "openai", null, "sk-x", Map.of()))
			.model("gpt-5.6")
			.build();
		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime.launch(settings);

		assertThat(spec.env()).doesNotContainKey("GOOSE_MODEL").doesNotContainKey("GOOSE_PROVIDER");
		assertThat(runtime.appliedOutOfBand(PortableOption.MODEL, settings)).isFalse();
	}

	@Test
	void theTierThreeEnvBlockWinsOverTheAdaptersOwnDefaults() {
		AcpHarnessLaunchSpec.Stdio spec = (AcpHarnessLaunchSpec.Stdio) runtime
			.launch(settings().runtimeOptions(Map.of("env.GOOSE_DISABLE_KEYRING", "0")).build());

		assertThat(spec.env()).containsEntry("GOOSE_DISABLE_KEYRING", "0");
	}

	@Test
	void theProviderOptionIsFoundByIdOnlyBecauseGooseSendsNoCategoryForIt() {
		assertThat(runtime.configIdsFor(PortableOption.PROVIDER)).containsExactly("provider");
		assertThat(runtime.configCategoriesFor(PortableOption.PROVIDER)).isEmpty();
		assertThat(runtime.configCategoriesFor(PortableOption.MODEL)).containsExactly("model");
	}

	@Test
	void theToolNameComesFromGoosesOwnMeta() {
		AcpSchema.ToolCallUpdate call = new AcpSchema.ToolCallUpdate("id", "Ran a shell command", null, null, null,
				null, null, Map.of("toolName", "developer__read_file"), null,
				Map.of("goose", Map.of("toolCall", Map.of("toolName", "developer__shell"))));

		assertThat(runtime.toolNameOf(call)).isEqualTo("developer__shell");
	}

	@Test
	void aCallsArgumentsNeverNameTheTool() {
		// What goose 1.64 sends: the arguments as rawInput, and a title built from the
		// tool's name with the most telling argument after it.
		AcpSchema.ToolCallUpdate call = new AcpSchema.ToolCallUpdate("id", "developer: shell · read_file", null, null,
				null, null, null, Map.of("name", "read_file", "toolName", "read_file"), null, null);

		assertThat(runtime.toolNameOf(call)).isEqualTo("developer: shell · read_file");
	}

	@Test
	void theTitleIsTheFallbackWhenGooseNamesTheToolNowhereElse() {
		AcpSchema.ToolCallUpdate call = new AcpSchema.ToolCallUpdate("id", "developer__text_editor", null, null, null,
				null, null, null, null, null);

		assertThat(runtime.toolNameOf(call)).isEqualTo("developer__text_editor");
	}

	// --- the served transport
	// ---------------------------------------------------------------

	private AcpHarnessLaunchSpec.WebSocket served(Map<String, Object> serve) {
		AcpHarnessSettings settings = AcpHarnessSettings.builder("goose", workspace)
			.runtimeOptions(Map.of("serve", serve))
			.build();
		return (AcpHarnessLaunchSpec.WebSocket) runtime.launch(settings);
	}

	@Test
	void stdioIsTheDefaultTransport() {
		assertThat(runtime.launch(AcpHarnessSettings.builder("goose", workspace).build()))
			.isInstanceOf(AcpHarnessLaunchSpec.Stdio.class);
	}

	@Test
	void theServedTransportStartsGooseServeAndPointsAtItsAcpEndpoint() {
		AcpHarnessLaunchSpec.WebSocket spec = served(Map.of("transport", "websocket", "port", "45231"));

		assertThat(spec.uri()).isEqualTo(URI.create("ws://127.0.0.1:45231/acp"));
		assertThat(spec.process().healthUri()).isEqualTo(URI.create("http://127.0.0.1:45231/health"));
		assertThat(spec.process().args()).containsExactly("serve", "--host", "127.0.0.1", "--port", "45231");
	}

	@Test
	void portZeroAsksTheOperatingSystemForOne() {
		AcpHarnessLaunchSpec.WebSocket spec = served(Map.of("transport", "websocket", "port", "0"));

		assertThat(spec.uri().getPort()).isGreaterThan(0);
	}

	/**
	 * The generated secret has to reach two places at once — the server's environment and
	 * this client's upgrade header — and the server refuses every connection if they
	 * disagree.
	 */
	@Test
	void theGeneratedSecretReachesBothTheServerAndTheHeader() {
		AcpHarnessLaunchSpec.WebSocket spec = served(Map.of("transport", "websocket"));

		String fromEnvironment = spec.process().env().get("GOOSE_SERVER__SECRET_KEY");
		assertThat(fromEnvironment).isNotBlank().hasSize(64);
		assertThat(spec.headers()).containsEntry("X-Secret-Key", fromEnvironment);
	}

	@Test
	void eachLaunchGetsItsOwnSecret() {
		assertThat(served(Map.of("transport", "websocket")).headers().get("X-Secret-Key"))
			.isNotEqualTo(served(Map.of("transport", "websocket")).headers().get("X-Secret-Key"));
	}

	@Test
	void builtinsAndTheHardeningEnvironmentSurviveTheSwitchOfTransport() {
		AcpHarnessSettings settings = AcpHarnessSettings.builder("goose", workspace)
			.runtimeOptions(Map.of("serve", Map.of("transport", "websocket"), "builtins", "developer"))
			.build();

		AcpHarnessLaunchSpec.WebSocket spec = (AcpHarnessLaunchSpec.WebSocket) runtime.launch(settings);

		assertThat(spec.process().args()).contains("--with-builtin", "developer");
		assertThat(spec.process().env()).containsEntry("GOOSE_DISABLE_KEYRING", "1");
	}

	@Test
	void vouchesForTheForkGooseDoesNotAdvertise() {
		assertThat(runtime.unadvertisedOperations()).containsExactly(AcpHarnessSessions.Operation.FORK);
	}

}
