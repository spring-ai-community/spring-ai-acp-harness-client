package org.springaicommunity.acp.harness.boot;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.codex.CodexRuntime;
import org.springaicommunity.acp.harness.goose.GooseRuntime;
import org.springaicommunity.acp.harness.opencode.OpenCodeRuntime;
import org.springaicommunity.acp.harness.config.EnvironmentSettings;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.PoolSettings;
import org.springaicommunity.acp.harness.executor.AcpHarnessExecutor;
import org.springaicommunity.acp.harness.workspace.FileSystemAccess;
import org.springaicommunity.acp.harness.config.McpServerSpec;
import org.springaicommunity.acp.harness.config.OnUnsupported;
import org.springaicommunity.acp.harness.config.ProviderSpec;
import org.springaicommunity.acp.harness.config.RuntimeOptions;
import org.springaicommunity.acp.harness.permission.PermissionPolicy;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Binding and wiring only — no agent is started. {@code AcpHarnessClient} is stubbed out
 * so these stay fast and run anywhere.
 */
class AcpAutoConfigurationTests {

	/** Auto-configuration alone, with nothing stubbed. */
	private final ApplicationContextRunner plain = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(AcpAutoConfiguration.class));

	/**
	 * The same, with the client stubbed so no agent subprocess is started, and no agent
	 * named.
	 */
	private final ApplicationContextRunner unnamed = plain.withUserConfiguration(StubClient.class);

	/**
	 * What most tests want. Every adapter is on this module's test classpath, so an
	 * application in this position has to name one.
	 */
	private final ApplicationContextRunner runner = unnamed.withPropertyValues("spring.ai.acp.harness.runtime=goose");

	@Test
	void bindsPortableOptions() {
		runner
			.withPropertyValues("spring.ai.acp.harness.runtime=goose", "spring.ai.acp.harness.model=claude-sonnet-5",
					"spring.ai.acp.harness.timeout=90s", "spring.ai.acp.harness.on-unsupported=fail")
			.run(context -> {
				AcpHarnessSettings settings = context.getBean(AcpHarnessSettings.class);
				assertThat(settings.runtime()).isEqualTo("goose");
				assertThat(settings.model()).isEqualTo("claude-sonnet-5");
				assertThat(settings.timeout()).isEqualTo(Duration.ofSeconds(90));
				assertThat(settings.onUnsupported()).isEqualTo(OnUnsupported.FAIL);
			});
	}

	@Test
	void defaultsToDenyingToolPermissions() {
		runner.run(context -> {
			PermissionPolicy policy = context.getBean(AcpHarnessSettings.class).permissions();
			AcpSchema.PermissionOption allow = new AcpSchema.PermissionOption("a", "Allow",
					AcpSchema.PermissionOptionKind.ALLOW_ONCE);
			AcpSchema.PermissionOption reject = new AcpSchema.PermissionOption("r", "Reject",
					AcpSchema.PermissionOptionKind.REJECT_ONCE);

			assertThat(policy.decide("developer__shell", List.of(allow, reject))).isEqualTo(reject);
		});
	}

	@Test
	void askPutsTheQuestionToThePermissionPromptBean() {
		AcpSchema.PermissionOption allow = new AcpSchema.PermissionOption("a", "Allow",
				AcpSchema.PermissionOptionKind.ALLOW_ONCE);
		List<String> asked = new java.util.ArrayList<>();
		org.springaicommunity.acp.harness.permission.PermissionPrompt prompt = question -> {
			asked.add(question.describe());
			return allow;
		};
		runner.withBean(org.springaicommunity.acp.harness.permission.PermissionPrompt.class, () -> prompt)
			.withPropertyValues("spring.ai.acp.harness.permissions.policy=ask")
			.run(context -> {
				PermissionPolicy policy = context.getBean(AcpHarnessSettings.class).permissions();

				assertThat(policy.decide("developer__shell", List.of(allow))).isEqualTo(allow);
				assertThat(asked).containsExactly("developer__shell");
			});
	}

	@Test
	void askWithNobodyToAskFailsToStartAndSaysWhatIsMissing() {
		runner.withPropertyValues("spring.ai.acp.harness.permissions.policy=ask")
			.run(context -> assertThat(context).hasFailed()
				.getFailure()
				.rootCause()
				.hasMessageContaining("spring-ai-acp-harness-client-console"));
	}

	@Test
	void aPermissionPromptAloneDoesNotOverrideTheConfiguredPolicy() {
		org.springaicommunity.acp.harness.permission.PermissionPrompt prompt = question -> {
			throw new AssertionError("nobody should have been asked");
		};
		runner.withBean(org.springaicommunity.acp.harness.permission.PermissionPrompt.class, () -> prompt)
			.run(context -> {
				AcpSchema.PermissionOption reject = new AcpSchema.PermissionOption("r", "Reject",
						AcpSchema.PermissionOptionKind.REJECT_ONCE);

				assertThat(context.getBean(AcpHarnessSettings.class).permissions().decide("t", List.of(reject)))
					.isEqualTo(reject);
			});
	}

	@Test
	void bindsHttpAndStdioMcpServers() {
		runner
			.withPropertyValues("spring.ai.acp.harness.mcp-servers[0].name=remote",
					"spring.ai.acp.harness.mcp-servers[0].url=https://tools.example.com/mcp",
					"spring.ai.acp.harness.mcp-servers[0].headers.Authorization=Bearer token",
					"spring.ai.acp.harness.mcp-servers[1].name=local",
					"spring.ai.acp.harness.mcp-servers[1].command=/usr/bin/helper",
					"spring.ai.acp.harness.mcp-servers[1].args[0]=serve")
			.run(context -> {
				List<McpServerSpec> servers = context.getBean(AcpHarnessSettings.class).mcpServers();
				assertThat(servers).hasSize(2);
				assertThat(servers.get(0)).isInstanceOf(McpServerSpec.Http.class);
				assertThat(servers.get(1)).isInstanceOf(McpServerSpec.Stdio.class);
			});
	}

	@Test
	void aServerWhoseUrlTheApplicationProvidesMayLeaveItOut() {
		runner
			.withPropertyValues("spring.ai.acp.harness.mcp-servers[0].name=github",
					"spring.ai.acp.harness.mcp-servers[0].auth=provided")
			.run(context -> assertThat(context.getBean(AcpHarnessSettings.class).mcpServers())
				.containsExactly(McpServerSpec.Http.provided("github", Map.of())));
	}

	@Test
	void aServerWithoutAUrlOrCommandIsStillAMistakeUnlessItsUrlIsProvided() {
		runner.withPropertyValues("spring.ai.acp.harness.mcp-servers[0].name=github")
			.run(context -> assertThat(context).hasFailed());
		runner
			.withPropertyValues("spring.ai.acp.harness.mcp-servers[0].name=github",
					"spring.ai.acp.harness.mcp-servers[0].auth=oauth")
			.run(context -> assertThat(context).hasFailed());
	}

	@Test
	void providedAppliesOnlyToHttpServers() {
		runner
			.withPropertyValues("spring.ai.acp.harness.mcp-servers[0].name=local",
					"spring.ai.acp.harness.mcp-servers[0].command=/usr/bin/x",
					"spring.ai.acp.harness.mcp-servers[0].auth=provided")
			.run(context -> assertThat(context).hasFailed());
	}

	@Test
	void aSkillWithAUrlIsFetchedAndOneWithoutIsBundled() {
		runner
			.withPropertyValues("spring.ai.acp.harness.skills[0].path=skills/local",
					"spring.ai.acp.harness.skills[1].url=https://github.com/owner/private",
					"spring.ai.acp.harness.skills[1].path=skills/remote",
					"spring.ai.acp.harness.skills[1].token=ghp_secret")
			.run(context -> {
				List<org.springaicommunity.acp.harness.config.SkillSpec> skills = context
					.getBean(AcpHarnessSettings.class)
					.skills();
				assertThat(skills.get(0))
					.isEqualTo(org.springaicommunity.acp.harness.config.SkillSpec.Bundled.of("skills/local"));
				assertThat(skills.get(1)).isInstanceOfSatisfying(
						org.springaicommunity.acp.harness.config.SkillSpec.Git.class,
						git -> assertThat(git.token()).isEqualTo("ghp_secret"));
			});
	}

	@Test
	void aTokenWithoutARepositoryIsAMistake() {
		runner
			.withPropertyValues("spring.ai.acp.harness.skills[0].path=skills/local",
					"spring.ai.acp.harness.skills[0].token=ghp_secret")
			.run(context -> assertThat(context).hasFailed());
	}

	@Test
	void defaultsToCarryingOnWhenTheAgentCannotLoadAnMcpServer() {
		runner.run(context -> assertThat(context.getBean(AcpHarnessSettings.class).mcp())
			.isEqualTo(org.springaicommunity.acp.harness.config.McpSettings.defaults()));
	}

	@Test
	void anMcpCredentialsProviderAndPrincipalResolverAreTakenFromTheContext() {
		org.springaicommunity.acp.harness.mcp.McpCredentialsProvider provider = (server, principal) -> null;
		org.springaicommunity.acp.harness.session.SessionPrincipalResolver resolver = () -> org.springaicommunity.acp.harness.session.SessionPrincipal
			.of("alice");
		runner.withBean(org.springaicommunity.acp.harness.mcp.McpCredentialsProvider.class, () -> provider)
			.withBean(org.springaicommunity.acp.harness.session.SessionPrincipalResolver.class, () -> resolver)
			.withPropertyValues("spring.ai.acp.harness.mcp.on-server-failure=fail")
			.run(context -> {
				org.springaicommunity.acp.harness.config.McpSettings mcp = context.getBean(AcpHarnessSettings.class)
					.mcp();
				assertThat(mcp.credentials()).isSameAs(provider);
				assertThat(mcp.principals()).isSameAs(resolver);
				assertThat(mcp.onServerFailure())
					.isEqualTo(org.springaicommunity.acp.harness.config.McpSettings.OnServerFailure.FAIL);
			});
	}

	@Test
	void anApplicationThatWouldRatherNotStartWithoutItsToolsSaysSo() {
		runner
			.withPropertyValues("spring.ai.acp.harness.mcp.on-server-failure=fail",
					"spring.ai.acp.harness.mcp.detect-timeout=750ms")
			.run(context -> {
				org.springaicommunity.acp.harness.config.McpSettings mcp = context.getBean(AcpHarnessSettings.class)
					.mcp();
				assertThat(mcp.onServerFailure())
					.isEqualTo(org.springaicommunity.acp.harness.config.McpSettings.OnServerFailure.FAIL);
				assertThat(mcp.detectTimeout()).isEqualTo(java.time.Duration.ofMillis(750));
			});
	}

	@Test
	void rejectsAPlainHttpMcpServerOnTheOpenInternet() {
		runner
			.withPropertyValues("spring.ai.acp.harness.mcp-servers[0].name=remote",
					"spring.ai.acp.harness.mcp-servers[0].url=http://tools.example.com/mcp")
			.run(context -> assertThat(context).hasFailed());
	}

	@Test
	void registersEveryAdapterOnTheClasspath() {
		// The completion test for this milestone in miniature: one application, three
		// agents, and the
		// only thing that chooses between them is spring.ai.acp.harness.runtime.
		runner.run(context -> assertThat(context.getBeansOfType(AcpHarnessRuntime.class).values())
			.extracting(AcpHarnessRuntime::id)
			.containsExactlyInAnyOrder("goose", "codex", "opencode"));
	}

	@Test
	void selectsWhicheverRuntimeThePropertyNames() {
		for (String id : List.of("goose", "codex", "opencode")) {
			runner.withPropertyValues("spring.ai.acp.harness.runtime=" + id)
				.run(context -> assertThat(context).hasNotFailed()
					.getBean(SelectedRuntime.class)
					.satisfies(selected -> assertThat(selected.runtime().id()).isEqualTo(id)));
		}
	}

	@Test
	void theOnlyAdapterOnTheClasspathNeedsNoNaming() {
		// What a runtime starter gives an application: one adapter, and nothing to
		// configure.
		unnamed.withClassLoader(new FilteredClassLoader(GooseRuntime.class, OpenCodeRuntime.class))
			.withPropertyValues("spring.ai.acp.harness.runtimes.codex.config-toml.model_reasoning_effort=high")
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context.getBean(SelectedRuntime.class).runtime()).isInstanceOf(CodexRuntime.class);
				AcpHarnessSettings settings = context.getBean(AcpHarnessSettings.class);
				assertThat(settings.runtime()).isEqualTo("codex");
				assertThat(settings.runtimeHome().getFileName()).hasToString("codex");
				assertThat(settings.runtimeOptions().section("config-toml")).containsKey("model_reasoning_effort");
			});
	}

	@Test
	void thereIsNoDefaultAgentAmongSeveral() {
		unnamed.run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure()).rootCause()
				.hasMessageContaining("more than one runtime adapter")
				.hasMessageContaining("[codex, goose, opencode]");
		});
	}

	@Test
	void theRegistryAloneDoesNotChooseAnAgent() {
		// It can supply dozens, so being on the classpath says nothing about which one to
		// run.
		unnamed.withClassLoader(new FilteredClassLoader(GooseRuntime.class, CodexRuntime.class, OpenCodeRuntime.class))
			.withPropertyValues("spring.ai.acp.harness.registry.offline=true")
			.run(context -> {
				assertThat(context).hasFailed();
				assertThat(context.getStartupFailure()).rootCause()
					.hasMessageContaining("no runtime adapter is on the classpath")
					.hasMessageContaining("spring-ai-acp-harness-client-boot-starter-goose")
					.hasMessageContaining("available from the ACP registry");
			});
	}

	@Test
	void passesRuntimeSpecificOptionsToTheSelectedRuntimeOnly() {
		runner
			.withPropertyValues("spring.ai.acp.harness.runtime=goose",
					"spring.ai.acp.harness.runtimes.goose.builtins=developer,todo",
					"spring.ai.acp.harness.runtimes.codex.package=ignored")
			.run(context -> {
				RuntimeOptions options = context.getBean(AcpHarnessSettings.class).runtimeOptions();
				assertThat(options.textList("builtins")).containsExactly("developer", "todo");
				assertThat(options.text("package")).isNull();
			});
	}

	@Test
	void bindsANestedRuntimeSpecificBlock() {
		// Tier 3 passes an agent's own configuration through untouched, and that is not
		// always flat.
		runner
			.withPropertyValues("spring.ai.acp.harness.runtime=codex",
					"spring.ai.acp.harness.runtimes.codex.config-toml.model_reasoning_effort=high",
					"spring.ai.acp.harness.runtimes.codex.config-toml.sandbox.mode=read-only")
			.run(context -> {
				RuntimeOptions options = context.getBean(AcpHarnessSettings.class).runtimeOptions();
				assertThat(options.section("config-toml")).containsKey("model_reasoning_effort");
				assertThat(options.text("config-toml.sandbox.mode")).isEqualTo("read-only");
			});
	}

	@Test
	void failsFastWhenRuntimeSpecificOptionsNameARuntimeNobodyRegistered() {
		// 'gemini' used to belong here and no longer does: the registry provider vouches
		// for it.
		// What must still fail is an id nothing can supply, which is the typo this check
		// exists for.
		runner.withPropertyValues("spring.ai.acp.harness.runtimes.gooze.model=gpt-5.4-mini").run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure()).rootCause()
				.hasMessageContaining("unregistered runtime(s) [gooze]")
				.hasMessageContaining("[codex, goose, opencode]");
		});
	}

	@Test
	void failsFastWhenTheSelectedRuntimeIsNotRegistered() {
		runner.withPropertyValues("spring.ai.acp.harness.runtime=not-an-agent").run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure()).rootCause()
				.hasMessageContaining("No AcpHarnessRuntime registered")
				.hasMessageContaining("available from the ACP registry");
		});
	}

	@Test
	void resolvesARuntimeNoAdapterClaimsFromTheRegistry() {
		// The M4 claim, at its smallest: an agent nobody wrote an adapter for, selected
		// by property.
		// Nothing is downloaded here — the entry is read from the bundled snapshot, and
		// the agent
		// itself would be fetched on the first turn.
		runner.withPropertyValues("spring.ai.acp.harness.runtime=gemini", "spring.ai.acp.harness.registry.offline=true")
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context.getBean(SelectedRuntime.class).runtime().id()).isEqualTo("gemini");
				assertThat(context.getBean(SelectedRuntime.class).runtime())
					.isInstanceOf(org.springaicommunity.acp.harness.registry.RegistryAcpHarnessRuntime.class);
			});
	}

	@Test
	void runsAConfiguredCommandForAnAgentNobodyKnows() {
		runner
			.withPropertyValues("spring.ai.acp.harness.runtime=my-agent",
					"spring.ai.acp.harness.runtimes.my-agent.command=/opt/my-agent/bin/my-agent",
					"spring.ai.acp.harness.registry.offline=true")
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context.getBean(SelectedRuntime.class).runtime())
					.isInstanceOf(org.springaicommunity.acp.harness.runtime.CommandAcpHarnessRuntime.class)
					.extracting(org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime::id)
					.isEqualTo("my-agent");
			});
	}

	@Test
	@DisplayName("a command for a registry agent is the registry runtime's to apply, with the registry's arguments")
	void aCommandForARegistryAgentStillUsesTheRegistryEntry() {
		runner
			.withPropertyValues("spring.ai.acp.harness.runtime=github-copilot-cli",
					"spring.ai.acp.harness.runtimes.github-copilot-cli.command=/opt/homebrew/bin/copilot",
					"spring.ai.acp.harness.registry.offline=true")
			.run(context -> assertThat(context.getBean(SelectedRuntime.class).runtime())
				.isInstanceOf(org.springaicommunity.acp.harness.registry.RegistryAcpHarnessRuntime.class));
	}

	@Test
	void anUnknownAgentWithoutACommandSaysHowToGiveItOne() {
		runner
			.withPropertyValues("spring.ai.acp.harness.runtime=my-agent",
					"spring.ai.acp.harness.registry.enabled=false")
			.run(context -> {
				assertThat(context).hasFailed();
				assertThat(context.getStartupFailure()).rootCause()
					.hasMessageContaining("No AcpHarnessRuntime registered")
					.hasMessageContaining("spring.ai.acp.harness.runtimes.my-agent.command");
			});
	}

	@Test
	void aBlockThatNamesItsOwnCommandIsNotATypoEvenWhenAnotherRuntimeIsSelected() {
		runner
			.withPropertyValues("spring.ai.acp.harness.runtime=goose",
					"spring.ai.acp.harness.runtimes.my-agent.command=/opt/my-agent/bin/my-agent")
			.run(context -> assertThat(context).hasNotFailed());
	}

	@Test
	void prefersACompiledAdapterOverTheRegistryForTheSameAgent() {
		// Both can supply 'goose'. The adapter wins, because it knows things the
		// catalogue does not:
		// where goose hides a tool name, that its provider option has no category, and
		// how to serve.
		runner.withPropertyValues("spring.ai.acp.harness.runtime=goose", "spring.ai.acp.harness.registry.offline=true")
			.run(context -> assertThat(context.getBean(SelectedRuntime.class).runtime())
				.isInstanceOf(GooseRuntime.class));
	}

	@Test
	void doesNotConsultTheRegistryWhenItIsTurnedOff() {
		runner
			.withPropertyValues("spring.ai.acp.harness.runtime=gemini", "spring.ai.acp.harness.registry.enabled=false")
			.run(context -> {
				assertThat(context).hasFailed();
				assertThat(context.getStartupFailure()).rootCause()
					.hasMessageContaining("No AcpHarnessRuntime registered");
			});
	}

	@Test
	void worksWithoutTheRegistryModuleOnTheClasspath() {
		// The same condition trap as the adapters: a class-level @ConditionalOnClass can
		// hold when
		// the class is genuinely absent, and a @Bean-level one cannot.
		runner
			.withClassLoader(
					new FilteredClassLoader(org.springaicommunity.acp.harness.registry.AcpHarnessRegistry.class))
			.withPropertyValues("spring.ai.acp.harness.runtime=goose")
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context).hasSingleBean(AcpHarnessSettings.class);
				assertThat(context)
					.doesNotHaveBean(org.springaicommunity.acp.harness.runtime.AcpHarnessRuntimeProvider.class);
			});
	}

	@Test
	void offersProtocolVersionOneUnlessTheFlagSaysOtherwise() {
		runner.run(context -> assertThat(context.getBean(AcpHarnessSettings.class).protocol().maxVersion())
			.isEqualTo(org.springaicommunity.acp.harness.protocol.AcpProtocol.V1));
	}

	@Test
	void bindsTheProtocolFeatureFlag() {
		runner
			.withPropertyValues("spring.ai.acp.harness.protocol.max-version=2",
					"spring.ai.acp.harness.protocol.strict=true")
			.run(context -> {
				assertThat(context.getBean(AcpHarnessSettings.class).protocol().maxVersion()).isEqualTo(2);
				assertThat(context.getBean(AcpHarnessSettings.class).protocol().strict()).isTrue();
				assertThat(context.getBean(AcpHarnessSettings.class).protocol().offersDraft()).isTrue();
			});
	}

	@Test
	void registersMicrometerObservationsWhenMicrometerIsPresent() {
		runner.run(context -> assertThat(
				context.getBean(org.springaicommunity.acp.harness.observation.AcpHarnessObservations.class))
			.isInstanceOf(org.springaicommunity.acp.harness.observation.MicrometerAcpHarnessObservations.class));
	}

	@Test
	void doesNotObserveWhenTheApplicationTurnsItOff() {
		runner.withPropertyValues("spring.ai.acp.harness.observations.enabled=false")
			.run(context -> assertThat(context)
				.doesNotHaveBean(org.springaicommunity.acp.harness.observation.AcpHarnessObservations.class));
	}

	@Test
	void worksWithoutMicrometerOnTheClasspath() {
		runner.withClassLoader(new FilteredClassLoader(io.micrometer.observation.ObservationRegistry.class))
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context).hasSingleBean(AcpHarnessSettings.class);
			});
	}

	@Test
	void bindsTheProviderBlockAndKeepsTheKeyOutOfItsOwnToString() {
		runner
			.withPropertyValues("spring.ai.acp.harness.provider.id=acme-ai",
					"spring.ai.acp.harness.provider.api-type=openai",
					"spring.ai.acp.harness.provider.base-url=https://ai.example.com/v1",
					"spring.ai.acp.harness.provider.api-key=sk-secret",
					"spring.ai.acp.harness.provider.headers.X-Tenant=acme")
			.run(context -> {
				ProviderSpec provider = context.getBean(AcpHarnessSettings.class).provider();
				assertThat(provider.id()).isEqualTo("acme-ai");
				assertThat(provider.apiType()).isEqualTo("openai");
				assertThat(provider.findApiKey()).isEqualTo("sk-secret");
				assertThat(provider.headers()).containsEntry("X-Tenant", "acme");
				assertThat(provider)
					.hasToString("ProviderSpec[id=acme-ai, apiType=openai, baseUrl=https://ai.example.com/v1, "
							+ "apiKey=***, headers=[X-Tenant]]");
			});
	}

	@Test
	void rejectsAProviderEndpointOnPlainHttp() {
		runner.withPropertyValues("spring.ai.acp.harness.provider.base-url=http://ai.example.com/v1")
			.run(context -> assertThat(context).hasFailed());
	}

	@Test
	void rejectsAProviderHeaderCarryingALineBreak() {
		runner.withPropertyValues("spring.ai.acp.harness.provider.headers.X-Bad=value\ninjected: yes")
			.run(context -> assertThat(context).hasFailed());
	}

	@Test
	void theRuntimeHomeDefaultsOutsideTheWorkspace() {
		runner.run(context -> {
			AcpHarnessSettings settings = context.getBean(AcpHarnessSettings.class);
			assertThat(settings.runtimeHome()).isAbsolute().doesNotExist();
			assertThat(settings.runtimeHome().startsWith(settings.workspace())).isFalse();
			assertThat(settings.runtimeHome().getFileName()).hasToString("goose");
		});
	}

	@Test
	void theRuntimeHomeCanBeNamed() {
		runner.withPropertyValues("spring.ai.acp.harness.runtime-home=/var/lib/spring-ai-acp-harness-client")
			.run(context -> assertThat(context.getBean(AcpHarnessSettings.class).runtimeHome())
				.isEqualTo(java.nio.file.Path.of("/var/lib/spring-ai-acp-harness-client")));
	}

	@Test
	void anAdapterWhoseClassIsNotOnTheClasspathIsNotRegistered() {
		// The reason each adapter registers from a nested configuration: the condition
		// has to hold
		// when the class is genuinely absent, which is the normal case for an optional
		// dependency.
		runner.withClassLoader(new FilteredClassLoader(CodexRuntime.class, OpenCodeRuntime.class))
			.run(context -> assertThat(context.getBeansOfType(AcpHarnessRuntime.class).values())
				.extracting(AcpHarnessRuntime::id)
				.containsExactly("goose"));
	}

	@Test
	void anApplicationReplacesABundledAdapterByReusingItsBeanName() {
		runner.withUserConfiguration(OwnGoose.class).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context.getBean("gooseHarnessRuntime", AcpHarnessRuntime.class))
				.isInstanceOf(OwnGoose.Replacement.class);
		});
	}

	@Test
	void twoAdaptersForTheSameAgentIsAnErrorRatherThanATieToBeBroken() {
		runner.withUserConfiguration(SecondGoose.class).run(context -> {
			assertThat(context).hasFailed();
			assertThat(context.getStartupFailure()).rootCause()
				.hasMessageContaining("More than one AcpHarnessRuntime is registered for [goose]");
		});
	}

	@Test
	void lendsTheAgentNothingByDefault() {
		runner.run(context -> {
			AcpHarnessSettings settings = context.getBean(AcpHarnessSettings.class);
			assertThat(settings.filesystem().read()).isFalse();
			assertThat(settings.filesystem().write()).isFalse();
			assertThat(settings.terminal().enabled()).isFalse();
		});
	}

	@Test
	void inheritsTheEnvironmentByDefault() {
		runner.run(context -> {
			AcpHarnessSettings settings = context.getBean(AcpHarnessSettings.class);
			assertThat(settings.environment()).isEqualTo(EnvironmentSettings.inherited());
		});
	}

	@Test
	void bindsEnvironmentIsolation() {
		runner
			.withPropertyValues("spring.ai.acp.harness.environment.inherit=false",
					"spring.ai.acp.harness.environment.pass-through=GH_*,JAVA_HOME")
			.run(context -> {
				AcpHarnessSettings settings = context.getBean(AcpHarnessSettings.class);
				assertThat(settings.environment())
					.isEqualTo(EnvironmentSettings.isolated(List.of("GH_*", "JAVA_HOME")));
				assertThat(settings.environment().passes("VCAP_SERVICES")).isFalse();
			});
	}

	@Test
	void refusesAPassThroughEntryThatIsNotAName() {
		runner
			.withPropertyValues("spring.ai.acp.harness.environment.inherit=false",
					"spring.ai.acp.harness.environment.pass-through=*")
			.run(context -> assertThat(context.getStartupFailure()).rootCause()
				.hasMessageContaining("would pass every variable"));
	}

	@Test
	void bindsFilesystemAndTerminalAccess() {
		runner
			.withPropertyValues("spring.ai.acp.harness.filesystem.enabled=true",
					"spring.ai.acp.harness.filesystem.write=true", "spring.ai.acp.harness.terminal.enabled=true",
					"spring.ai.acp.harness.terminal.allowed-commands=mvn,git",
					"spring.ai.acp.harness.terminal.output-limit=64KB",
					"spring.ai.acp.harness.terminal.command-timeout=30s")
			.run(context -> {
				AcpHarnessSettings settings = context.getBean(AcpHarnessSettings.class);
				assertThat(settings.filesystem()).isEqualTo(FileSystemAccess.readWrite());
				assertThat(settings.terminal().permits("mvn")).isTrue();
				assertThat(settings.terminal().permits("rm")).isFalse();
				assertThat(settings.terminal().outputByteLimit()).isEqualTo(64 * 1024);
				assertThat(settings.terminal().commandTimeout()).isEqualTo(Duration.ofSeconds(30));
			});
	}

	/**
	 * {@code write} without {@code enabled} still lends reads: a writer that cannot read
	 * is a trap.
	 */
	@Test
	void writeImpliesRead() {
		runner.withPropertyValues("spring.ai.acp.harness.filesystem.write=true")
			.run(context -> assertThat(context.getBean(AcpHarnessSettings.class).filesystem())
				.isEqualTo(FileSystemAccess.readWrite()));
	}

	@Test
	void bindsThePool() {
		runner
			.withPropertyValues("spring.ai.acp.harness.pool.max-processes=4",
					"spring.ai.acp.harness.pool.max-sessions-per-process=8",
					"spring.ai.acp.harness.pool.max-restarts=2", "spring.ai.acp.harness.pool.session-ttl=15m")
			.run(context -> {
				AcpHarnessSettings settings = context.getBean(AcpHarnessSettings.class);
				assertThat(settings.pool()).isEqualTo(new PoolSettings(4, 8, 2));
				assertThat(settings.pool().capacity()).isEqualTo(32);
				assertThat(settings.sessionTtl()).isEqualTo(Duration.ofMinutes(15));
			});
	}

	@Test
	void registersTheMigrationFacade() {
		runner.run(context -> assertThat(context).hasSingleBean(AcpHarnessExecutor.class));
	}

	@Test
	void backsOffEntirelyWhenDisabled() {
		plain.withPropertyValues("spring.ai.acp.harness.enabled=false")
			.run(context -> assertThat(context).hasNotFailed()
				.doesNotHaveBean(AcpHarnessSettings.class)
				.doesNotHaveBean(AcpHarnessClient.class));
	}

	/**
	 * Replaces the real client so no subprocess is started; everything else stays real.
	 */
	@Configuration(proxyBeanMethods = false)
	static class StubClient {

		@Bean
		AcpHarnessClient acpHarnessClient(SelectedRuntime selected, AcpHarnessSettings settings) {
			return org.mockito.Mockito.mock(AcpHarnessClient.class);
		}

	}

	/**
	 * An application with its own idea of how to launch Goose, named so the bundled one
	 * backs off.
	 */
	@Configuration(proxyBeanMethods = false)
	static class OwnGoose {

		@Bean("gooseHarnessRuntime")
		AcpHarnessRuntime gooseHarnessRuntime() {
			return new Replacement();
		}

		static class Replacement extends GooseRuntime {

			Replacement() {
				super("/opt/goose/bin/goose");
			}

		}

	}

	/** The same, but named something else, so both end up registered. */
	@Configuration(proxyBeanMethods = false)
	static class SecondGoose {

		@Bean
		AcpHarnessRuntime myOwnGoose() {
			return new GooseRuntime("/opt/goose/bin/goose");
		}

	}

}
