package org.springaicommunity.acp.harness.client;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.acp.harness.AcpHarnessClientException;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.runtime.AcpHarnessLaunchSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A command this JVM cannot run is refused before anything starts, with a message that
 * says what to change.
 */
@DisabledOnOs(OS.WINDOWS)
class AcpHarnessClientFactoryLaunchTests {

	private static final String MISSING = "spring-ai-acp-harness-client-no-such-agent";

	@TempDir
	Path workspace;

	@Test
	@DisplayName("a bare name not on the PATH names the property and the usual reason")
	void aProgramNotOnThePath() {
		assertThatThrownBy(() -> AcpHarnessClientFactory.create(runtime(stdio(MISSING)), settings()))
			.isInstanceOf(AcpHarnessClientException.class)
			.hasMessageContaining("Runtime 'probe' starts '" + MISSING + "', which is not on this JVM's PATH")
			.hasMessageContaining("spring.ai.acp.harness.runtimes.probe.command")
			.hasMessageContaining("shell startup files");
	}

	@Test
	void aPathThatIsNotAnExecutableFile() {
		String missing = workspace.resolve("bin/agent").toString();

		assertThatThrownBy(() -> AcpHarnessClientFactory.create(runtime(stdio(missing)), settings()))
			.isInstanceOf(AcpHarnessClientException.class)
			.hasMessageContaining("'" + missing + "', which is not an executable file")
			.hasMessageContaining("spring.ai.acp.harness.runtimes.probe.command");
	}

	@Test
	void aServedAgentsProgramIsCheckedToo() {
		AcpHarnessLaunchSpec served = new AcpHarnessLaunchSpec.WebSocket(URI.create("ws://127.0.0.1:1/acp"), Map.of(),
				new AcpHarnessLaunchSpec.ManagedProcess(MISSING, List.of("serve"), Map.of(), null,
						AcpHarnessLaunchSpec.ManagedProcess.DEFAULT_STARTUP_TIMEOUT));

		assertThatThrownBy(() -> AcpHarnessClientFactory.create(runtime(served), settings()))
			.isInstanceOf(AcpHarnessClientException.class)
			.hasMessageContaining("not on this JVM's PATH");
	}

	private static AcpHarnessLaunchSpec stdio(String command) {
		return new AcpHarnessLaunchSpec.Stdio(command, List.of(), Map.of());
	}

	private static AcpHarnessRuntime runtime(AcpHarnessLaunchSpec launch) {
		return new AcpHarnessRuntime() {

			@Override
			public String id() {
				return "probe";
			}

			@Override
			public AcpHarnessLaunchSpec launch(AcpHarnessSettings settings) {
				return launch;
			}

		};
	}

	private AcpHarnessSettings settings() {
		return AcpHarnessSettings.builder("probe", workspace)
			.runtimeHome(workspace.resolve("home"))
			.timeout(Duration.ofSeconds(3))
			.build();
	}

}
