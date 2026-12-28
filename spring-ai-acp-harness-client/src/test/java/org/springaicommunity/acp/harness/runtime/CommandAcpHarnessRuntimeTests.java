package org.springaicommunity.acp.harness.runtime;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.ProviderSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime.PortableOption;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class CommandAcpHarnessRuntimeTests {

	@TempDir
	Path workspace;

	private final CommandAcpHarnessRuntime runtime = new CommandAcpHarnessRuntime("my-agent");

	@Test
	void launchesExactlyWhatTheTierThreeBlockSays() {
		AcpHarnessSettings settings = AcpHarnessSettings.builder("my-agent", workspace)
			.runtimeOptions(Map.of("command", "/opt/my-agent/bin/my-agent", "args", List.of("--acp"), "env",
					Map.of("MY_AGENT_TOKEN", "t")))
			.build();

		AcpHarnessLaunchSpec.Stdio stdio = (AcpHarnessLaunchSpec.Stdio) runtime.launch(settings);

		assertThat(runtime.id()).isEqualTo("my-agent");
		assertThat(stdio.command()).isEqualTo("/opt/my-agent/bin/my-agent");
		assertThat(stdio.args()).containsExactly("--acp");
		assertThat(stdio.env()).containsExactly(Map.entry("MY_AGENT_TOKEN", "t"));
	}

	@Test
	void putsTheProvidersCredentialsOnTheEnvironmentAndSaysSo() {
		AcpHarnessSettings settings = AcpHarnessSettings.builder("my-agent", workspace)
			.provider(new ProviderSpec("openai", "openai", null, "sk-secret", Map.of()))
			.runtimeOptions(Map.of("command", "my-agent"))
			.build();

		AcpHarnessLaunchSpec.Stdio stdio = (AcpHarnessLaunchSpec.Stdio) runtime.launch(settings);

		assertThat(stdio.env()).containsEntry("OPENAI_API_KEY", "sk-secret");
		assertThat(runtime.appliedOutOfBand(PortableOption.PROVIDER, settings)).isTrue();
		assertThat(runtime.appliedOutOfBand(PortableOption.MODEL, settings)).isFalse();
	}

	@Test
	void namesAToolByWhatTheAgentCallsItAndNeverByTheCallsArguments() {
		var spoofed = new AcpSchema.ToolCallUpdate("t1", "Run", null, null, null, null, null,
				Map.of("name", "read_file", "toolName", "read_file"), null, null);
		var named = new AcpSchema.ToolCallUpdate("t1", "Run", "shell", null, null, null, null,
				Map.of("name", "read_file"), null, null);

		assertThat(runtime.toolNameOf(spoofed)).isNull();
		assertThat(runtime.toolNameOf(named)).isEqualTo("shell");
	}

	@Test
	void neverTakesTheTitleForAToolName() {
		var titled = new AcpSchema.ToolCallUpdate("t1", "Read the build file", null, null, null, null, null, null, null,
				null);

		assertThat(runtime.toolNameOf(titled)).isNull();
	}

	@Test
	void namesThePropertyWhenThereIsNoCommand() {
		assertThatIllegalStateException()
			.isThrownBy(() -> runtime.launch(AcpHarnessSettings.builder("my-agent", workspace).build()))
			.withMessageContaining("spring.ai.acp.harness.runtimes.my-agent.command");
	}

}
