package org.springaicommunity.acp.harness.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.EnvironmentSettings;
import org.springaicommunity.acp.harness.runtime.AcpHarnessLaunchSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What a stdio agent started by {@link AcpHarnessClientFactory} can see of this JVM's
 * environment.
 *
 * <p>
 * The agent is a shell script that writes its environment to a file and exits, so the
 * handshake fails; what matters is what the process started with, and that is the real
 * launch path, through acp-core's transport. The build puts an application secret and an
 * agent setting on this JVM's environment (see the module's surefire configuration).
 */
@DisabledOnOs(OS.WINDOWS)
class AcpHarnessClientFactoryEnvironmentTests {

	private static final String APPLICATION_SECRET = "ACP_HARNESS_TEST_APPLICATION_SECRET";

	private static final String AGENT_SETTING = "ACP_HARNESS_TEST_AGENT_SETTING";

	@TempDir
	Path workspace;

	@TempDir
	Path scratch;

	@BeforeEach
	void requireTheBuildsEnvironment() {
		assumeTrue(System.getenv(APPLICATION_SECRET) != null && System.getenv(AGENT_SETTING) != null,
				"set by the build's surefire configuration");
	}

	@Test
	@DisplayName("an isolated agent sees the baseline, its adapter's own variables and its launch env, nothing else")
	void isolatedAgent() throws IOException {
		String seen = environmentOfAgentStartedWith(EnvironmentSettings.isolated(List.of()));

		assertThat(seen).contains("PATH=")
			.contains("SET_BY_ADAPTER=yes")
			.contains(AGENT_SETTING + "=for-the-agent")
			.doesNotContain(APPLICATION_SECRET);
	}

	@Test
	@DisplayName("an application can pass one of its own variables through by name")
	void passedThroughByName() throws IOException {
		String seen = environmentOfAgentStartedWith(EnvironmentSettings.isolated(List.of(APPLICATION_SECRET)));

		assertThat(seen).contains(APPLICATION_SECRET + "=not-for-the-agent");
	}

	@Test
	@DisplayName("by default the agent inherits this JVM's whole environment, as before")
	void inheritingAgent() throws IOException {
		String seen = environmentOfAgentStartedWith(EnvironmentSettings.inherited());

		assertThat(seen).contains(APPLICATION_SECRET + "=not-for-the-agent").contains("SET_BY_ADAPTER=yes");
	}

	private String environmentOfAgentStartedWith(EnvironmentSettings environment) throws IOException {
		Path dump = scratch.resolve("env.txt");
		Path script = scratch.resolve("agent.sh");
		Files.writeString(script, """
				#!/bin/sh
				env > "$1"
				exit 1
				""");
		AcpHarnessRuntime runtime = new AcpHarnessRuntime() {

			@Override
			public String id() {
				return "probe";
			}

			@Override
			public AcpHarnessLaunchSpec launch(AcpHarnessSettings settings) {
				return new AcpHarnessLaunchSpec.Stdio("/bin/sh", List.of(script.toString(), dump.toString()),
						Map.of("SET_BY_ADAPTER", "yes"));
			}

			@Override
			public List<String> environmentPassThrough() {
				return List.of("ACP_HARNESS_TEST_AGENT_*");
			}

		};
		AcpHarnessSettings settings = AcpHarnessSettings.builder("probe", workspace)
			.runtimeHome(scratch.resolve("home"))
			.timeout(Duration.ofSeconds(3))
			.environment(environment)
			.build();

		assertThatThrownBy(() -> AcpHarnessClientFactory.create(runtime, settings).close())
			.isInstanceOf(RuntimeException.class);

		return Files.readString(dump);
	}

}
