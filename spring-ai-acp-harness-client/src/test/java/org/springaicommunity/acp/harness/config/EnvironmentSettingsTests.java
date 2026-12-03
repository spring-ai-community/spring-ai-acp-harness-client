package org.springaicommunity.acp.harness.config;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EnvironmentSettingsTests {

	private static final Map<String, String> PARENT = Map.of("PATH", "/usr/bin", "HOME", "/home/app", "LC_ALL",
			"C.UTF-8", "OIDC_CLIENT_SECRET", "s3cret", "VCAP_SERVICES", "{}", "GH_HOST", "github.com");

	@Test
	@DisplayName("by default the agent inherits everything, as a child process does")
	void inheritsByDefault() {
		EnvironmentSettings settings = AcpHarnessSettings.builder("probe", java.nio.file.Path.of("").toAbsolutePath())
			.build()
			.environment();

		assertThat(settings.inherit()).isTrue();
		assertThat(settings.filter(PARENT)).isEqualTo(PARENT);
	}

	@Test
	@DisplayName("isolated, only the baseline and the named variables pass")
	void isolatedPassesOnlyTheBaselineAndTheNamed() {
		EnvironmentSettings settings = EnvironmentSettings.isolated(List.of("GH_*"));

		assertThat(settings.filter(PARENT)).containsOnlyKeys("PATH", "HOME", "LC_ALL", "GH_HOST");
	}

	@Test
	@DisplayName("narrowing a process environment in place removes what does not pass")
	void narrowsInPlace() {
		Map<String, String> process = new HashMap<>(PARENT);

		EnvironmentSettings.isolated(List.of()).narrow(process);

		assertThat(process).containsOnlyKeys("PATH", "HOME", "LC_ALL");
	}

	@Test
	@DisplayName("an inheriting environment is left alone")
	void inheritingLeavesTheProcessEnvironmentAlone() {
		Map<String, String> process = new HashMap<>(PARENT);

		EnvironmentSettings.inherited().narrow(process);

		assertThat(process).isEqualTo(PARENT);
	}

	@Test
	@DisplayName("names match without regard to case, so Windows' Path is PATH")
	void matchingIgnoresCase() {
		EnvironmentSettings settings = EnvironmentSettings.isolated(List.of("Gh_*"));

		assertThat(settings.passes("Path")).isTrue();
		assertThat(settings.passes("GH_TOKEN")).isTrue();
		assertThat(settings.passes("GHOST")).isFalse();
	}

	@Test
	@DisplayName("a runtime's own names are added once, and only where they are new")
	void addsARuntimesNames() {
		EnvironmentSettings settings = EnvironmentSettings.isolated(List.of("GH_*"))
			.withPassThrough(List.of("GH_*", "AGENT_*"));

		assertThat(settings.passThrough()).containsExactly("GH_*", "AGENT_*");
		assertThat(settings.withPassThrough(List.of())).isSameAs(settings);
	}

	@Test
	@DisplayName("an entry must be a variable name or a prefix of one")
	void rejectsWhatIsNotAName() {
		assertThatThrownBy(() -> EnvironmentSettings.isolated(List.of("*")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("inherit: true");
		assertThatThrownBy(() -> EnvironmentSettings.isolated(List.of("A*B")))
			.isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("'A*B'");
		assertThatThrownBy(() -> EnvironmentSettings.isolated(List.of("1PASSWORD")))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> EnvironmentSettings.isolated(List.of(" ")))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	@DisplayName("the baseline holds no credential an application keeps on its environment")
	void baselineHoldsNoApplicationSecret() {
		EnvironmentSettings settings = EnvironmentSettings.isolated(List.of());

		assertThat(List.of("VCAP_SERVICES", "VCAP_APPLICATION", "OIDC_CLIENT_SECRET", "OPENAI_API_KEY",
				"ANTHROPIC_API_KEY", "AWS_SECRET_ACCESS_KEY", "GITHUB_TOKEN", "DATABASE_URL",
				"SPRING_DATASOURCE_PASSWORD", "CF_INSTANCE_KEY", "HTTPS_PROXY"))
			.noneMatch(settings::passes);
	}

}
