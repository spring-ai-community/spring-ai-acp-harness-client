package org.springaicommunity.acp.harness.runtime;

import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.ProviderEnvironment;

import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * Runs whatever command the application configured for an agent no adapter and no
 * registry entry knows.
 *
 * <p>
 * For a custom ACP agent, or one built locally: the application names the program and
 * everything else, so the launch is exactly its tier-3 block:
 *
 * <pre>{@code
 * spring:
 *   ai:
 *     acp:
 *       harness:
 *         runtime: my-agent
 *         runtimes:
 *           my-agent:
 *             command: /opt/my-agent/bin/my-agent
 *             args: [--acp]
 *             env: { MY_AGENT_TOKEN: "${TOKEN}" }
 * }</pre>
 *
 * <p>
 * It knows no more about the agent than a registry agent's runtime does, and behaves the
 * same way: the negotiated tier reaches only the portable option vocabulary, tool names
 * come only from what the agent put in {@code rawInput}, and a provider's credentials go
 * onto the environment under their derived names. An agent that needs more than that
 * needs an adapter, which is an {@link AcpHarnessRuntime} bean.
 */
public class CommandAcpHarnessRuntime implements AcpHarnessRuntime {

	/** The tier-3 option naming the program. */
	public static final String COMMAND_OPTION = "command";

	private final String id;

	public CommandAcpHarnessRuntime(String id) {
		this.id = id;
	}

	@Override
	public String id() {
		return id;
	}

	@Override
	public AcpHarnessLaunchSpec launch(AcpHarnessSettings settings) {
		String command = settings.runtimeOptions().text(COMMAND_OPTION);
		if (command == null) {
			throw new IllegalStateException("Runtime '" + id + "' has no spring.ai.acp.harness.runtimes." + id + "."
					+ COMMAND_OPTION + " to run");
		}
		Map<String, String> env = AcpHarnessEnvironment.layered(Map.of(), ProviderEnvironment.of(settings.provider()),
				settings);
		return new AcpHarnessLaunchSpec.Stdio(command, settings.runtimeOptions().textList("args"), env);
	}

	/**
	 * Only an identifier the agent actually published, never the title: nothing here
	 * knows this agent's titles are stable, and a wrong answer would turn an allowlist
	 * into an approval.
	 */
	@Override
	public @Nullable String toolNameOf(AcpSchema.@Nullable ToolCallUpdate toolCall) {
		return ToolNames.fromRawInput(toolCall);
	}

	/**
	 * The provider still reaches an agent with no {@code provider} option, through the
	 * environment it starts with; saying so keeps {@code on-unsupported: fail} from
	 * firing on a configuration that is working.
	 */
	@Override
	public boolean appliedOutOfBand(PortableOption option, AcpHarnessSettings settings) {
		return option == PortableOption.PROVIDER && !ProviderEnvironment.of(settings.provider()).isEmpty();
	}

}
