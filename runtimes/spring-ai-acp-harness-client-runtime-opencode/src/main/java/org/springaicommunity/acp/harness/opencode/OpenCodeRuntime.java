package org.springaicommunity.acp.harness.opencode;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.PortableOption;
import org.springaicommunity.acp.harness.config.ProviderEnvironment;
import org.springaicommunity.acp.harness.config.ProviderSpec;
import org.springaicommunity.acp.harness.config.RuntimeOptions;
import org.springaicommunity.acp.harness.mcp.McpScope;
import org.springaicommunity.acp.harness.runtime.AcpHarnessEnvironment;
import org.springaicommunity.acp.harness.runtime.AcpHarnessLaunchSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.runtime.ConfigFiles;
import org.springaicommunity.acp.harness.runtime.Executables;

import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * Runs OpenCode as an ACP agent over stdio.
 *
 * <p>
 * The leanest of the three adapters, because OpenCode advertises the least:
 * {@code session/new} returns exactly two config options, {@code model} and {@code mode},
 * and neither the legacy {@code modes}/{@code models} states nor the providers
 * capability. Everything the negotiated tier can do here, it does through
 * {@code session/set_config_option}.
 *
 * <p>
 * One thing it does differently matters to the configuration model. OpenCode has no
 * separate provider option: the provider is the first segment of the model id, so its
 * models are named {@code openai/gpt-5.4-mini}. A portable {@code model: gpt-5.4-mini}
 * would therefore match nothing on a literal comparison. The core handles this —
 * {@code SelectMatcher} tries {@code <provider>/<model>} and then a unique suffix match —
 * so {@code spring.ai.acp.harness.model} means the same thing here as everywhere else,
 * with {@code spring.ai.acp.harness.provider.id} disambiguating when two providers offer
 * a model of the same name.
 *
 * <p>
 * Tier-3 options, under {@code spring.ai.acp.harness.runtimes.opencode}:
 *
 * <pre>{@code
 * command: /opt/opencode/bin/opencode
 * args: [ --print-logs ]
 * config: { theme: system }    # written as opencode.json, pointed at by OPENCODE_CONFIG
 * env: { OPENCODE_DISABLE_AUTOUPDATE: "1" }
 * }</pre>
 */
public class OpenCodeRuntime implements AcpHarnessRuntime {

	public static final String ID = "opencode";

	/**
	 * The buildpack, or an operator, can name the binary without touching application
	 * config.
	 */
	public static final String CLI_PATH_ENV = "OPENCODE_CLI_PATH";

	/**
	 * OpenCode reads its configuration from the file this names, in place of the ambient
	 * one.
	 */
	public static final String CONFIG_ENV = "OPENCODE_CONFIG";

	private static final String CONFIG_FILE = "opencode.json";

	/**
	 * The {@code _meta} key marking an update a subagent sent on its parent's session.
	 */
	static final String CHILD_SESSION_META = "opencode/child-session";

	/**
	 * What OpenCode loads to talk to an OpenAI-compatible endpoint it has no built-in
	 * entry for.
	 */
	private static final String COMPATIBLE_PACKAGE = "@ai-sdk/openai-compatible";

	/**
	 * The name a bring-your-own endpoint gets in the config when the application named
	 * none.
	 */
	private static final String DEFAULT_PROVIDER_KEY = "acp";

	private static final JsonMapper JSON = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

	/** A number as JSON writes one, so a version or an id with a leading zero is not. */
	private static final Pattern NUMBER = Pattern.compile("-?(0|[1-9]\\d*)(\\.\\d+)?");

	private final String executable;

	public OpenCodeRuntime() {
		this(Executables.fromEnvironment(CLI_PATH_ENV, ID));
	}

	public OpenCodeRuntime(String executable) {
		this.executable = executable;
	}

	@Override
	public String id() {
		return ID;
	}

	@Override
	public AcpHarnessLaunchSpec launch(AcpHarnessSettings settings) {
		RuntimeOptions options = settings.runtimeOptions();
		List<String> args = new ArrayList<>(List.of("acp"));
		args.addAll(options.textList("args"));
		return new AcpHarnessLaunchSpec.Stdio(options.text("command", executable), args, environment(settings));
	}

	/**
	 * Writes {@code opencode.json} into the runtime home when tier 3 asked for one, or
	 * when the application named an endpoint of its own.
	 *
	 * <p>
	 * Safe to relocate in a way Codex's home is not: {@code OPENCODE_CONFIG} names the
	 * config file alone, and OpenCode keeps its credentials elsewhere, so pointing it at
	 * a file this library owns does not cost the ambient installation its login.
	 */
	@Override
	public void provision(AcpHarnessSettings settings) {
		Map<String, Object> config = configFor(settings);
		if (!config.isEmpty()) {
			ConfigFiles.write(configFile(settings), json(config));
		}
	}

	static String json(Map<String, Object> config) {
		return JSON.writeValueAsString(typed(config)) + "\n";
	}

	/**
	 * A number or boolean that came through the configuration as text, as a number or
	 * boolean.
	 */
	private static @Nullable Object typed(@Nullable Object value) {
		if (value instanceof Map<?, ?> map) {
			Map<Object, @Nullable Object> typed = new LinkedHashMap<>();
			map.forEach((key, nested) -> typed.put(key, typed(nested)));
			return typed;
		}
		if (value instanceof List<?> list) {
			List<@Nullable Object> typed = new ArrayList<>();
			list.forEach(nested -> typed.add(typed(nested)));
			return typed;
		}
		if (!(value instanceof CharSequence text)) {
			return value;
		}
		String scalar = text.toString();
		if (scalar.equals("true") || scalar.equals("false")) {
			return Boolean.valueOf(scalar);
		}
		return NUMBER.matcher(scalar).matches() ? new BigDecimal(scalar) : scalar;
	}

	/**
	 * The application's own {@code config} block, over a description of its endpoint when
	 * it configured one.
	 *
	 * <p>
	 * OpenCode reaches a provider it was not built knowing about through the Vercel AI
	 * SDK's OpenAI-compatible package, declared in its config rather than through the
	 * environment, and its model ids are {@code provider/model} — so the endpoint and the
	 * model it serves are one entry. The key itself stays out of the file:
	 * {@code {env:...}} is OpenCode's own indirection, pointed at the variable
	 * {@link #environment} already exports.
	 *
	 * <p>
	 * Only for a bring-your-own endpoint. Against a provider OpenCode ships with, the
	 * model is a value it advertises and belongs on the wire, where the protocol reports
	 * what was applied.
	 *
	 * <p>
	 * The vendor the api type names is disabled alongside. The key this process holds for
	 * it is the endpoint's, exported under that vendor's variable, and OpenCode switches
	 * its built-in entry on for any key it finds there — measured against 1.18.31, 49
	 * {@code openai/*} models beside the endpoint's one. A model both offer would then
	 * match the vendor's entry by its {@code <provider>/<model>} spelling, and the
	 * endpoint's key would go to the vendor.
	 */
	private static Map<String, Object> configFor(AcpHarnessSettings settings) {
		Map<String, Object> config = new LinkedHashMap<>(endpointConfig(settings));
		config.putAll(settings.runtimeOptions().section("config"));
		return config;
	}

	private static Map<String, Object> endpointConfig(AcpHarnessSettings settings) {
		ProviderSpec provider = settings.provider();
		// A BYO endpoint is one with a base-url; findApiBase is that url, canonicalised.
		URI base = provider.findApiBase();
		String apiType = provider.findApiType();
		if (base == null || apiType == null) {
			return Map.of();
		}
		String id = endpointKey(provider);
		Map<String, Object> options = new LinkedHashMap<>();
		options.put("baseURL", base.toString());
		if (provider.findApiKey() != null) {
			options.put("apiKey", "{env:" + ProviderEnvironment.apiKeyVariable(apiType) + "}");
		}

		String providerId = provider.findId();
		String model = settings.findModel();
		Map<String, Object> endpoint = new LinkedHashMap<>();
		endpoint.put("npm", COMPATIBLE_PACKAGE);
		endpoint.put("name", providerId == null ? id : providerId);
		endpoint.put("options", options);
		if (model != null) {
			endpoint.put("models", Map.of(model, Map.of("name", model)));
		}

		Map<String, Object> config = new LinkedHashMap<>();
		config.put("provider", Map.of(id, endpoint));
		config.put("disabled_providers", List.of(provider.apiType()));
		if (model != null) {
			config.put("model", id + "/" + model);
		}
		return config;
	}

	/**
	 * The name the endpoint is entered under: the application's provider id, unless that
	 * id is just the api type.
	 *
	 * <p>
	 * {@code provider.id: openai} beside {@code api-type: openai} is the natural way to
	 * describe an OpenAI-compatible gateway, and goose reads it that way. OpenCode does
	 * not: an entry under the name of a provider it ships with is merged into that
	 * provider, and the built-in's own loader then runs on it. For {@code openai} that
	 * loader calls {@code sdk.responses(...)}, which the compatible package does not
	 * have, so every turn fails with {@code Z.responses is not a function} (measured
	 * against 1.18.31). The endpoint therefore goes under a name of its own, and the
	 * model is still found: the resolver's suffix match takes {@code acp/<model>} for a
	 * request of {@code <model>}.
	 */
	private static String endpointKey(ProviderSpec provider) {
		String id = provider.findId();
		return id != null && !id.equalsIgnoreCase(provider.apiType()) ? id : DEFAULT_PROVIDER_KEY;
	}

	@Override
	public List<String> configIdsFor(PortableOption option) {
		// Verified against opencode 1.18.31.
		return switch (option) {
			case MODEL -> List.of("model");
			case MODE -> List.of("mode");
			// Not a separate option: the provider is the model id's first segment.
			case PROVIDER -> List.of();
		};
	}

	/**
	 * A requested provider is not unsupported here, it is subsumed: it took effect as the
	 * prefix the model was matched with. Reporting it unsupported would fire
	 * {@code on-unsupported: fail} on a configuration that is working exactly as asked.
	 */
	@Override
	public boolean appliedOutOfBand(PortableOption option, AcpHarnessSettings settings) {
		return switch (option) {
			case PROVIDER -> settings.findModel() != null || settings.provider().hasCredentials();
			case MODEL -> !endpointConfig(settings).isEmpty() && settings.findModel() != null;
			case MODE -> false;
		};
	}

	/**
	 * OpenCode keeps MCP clients in per-directory instance state, one per server name,
	 * and {@code session/new} registers each declared server with {@code mcp.add}, which
	 * replaces the client of that name for every session in the directory. Every session
	 * here shares the workspace, so they would all call through the route of whichever
	 * session was opened last (measured against 1.18.33).
	 */
	@Override
	public McpScope mcpScope() {
		return McpScope.PROCESS;
	}

	/**
	 * OpenCode streams a subagent's output on the parent session, each update marked with
	 * {@value #CHILD_SESSION_META} in {@code _meta}, so a turn that starts one would
	 * otherwise return the subagent's words ahead of the agent's own (measured against
	 * 2.2.7 and 2.3.0). A client can ask for them on a separate
	 * {@code opencode/session/child_update} notification instead, but acp-core has no
	 * handler for a vendor notification, and the parent-session form keeps the subagent's
	 * tool calls in the turn, where they belong.
	 */
	@Override
	public boolean writtenBySubagent(AcpSchema.SessionUpdate chunk) {
		Map<String, Object> meta = switch (chunk) {
			case AcpSchema.AgentMessageChunk c -> c.meta();
			case AcpSchema.AgentThoughtChunk c -> c.meta();
			default -> null;
		};
		return meta != null && meta.get(CHILD_SESSION_META) != null;
	}

	/**
	 * OpenCode reads its configuration from {@code OPENCODE_*}, such as
	 * {@code OPENCODE_CONFIG}.
	 */
	@Override
	public List<String> environmentPassThrough() {
		return List.of("OPENCODE_*");
	}

	private Map<String, String> environment(AcpHarnessSettings settings) {
		Map<String, String> defaults = configFor(settings).isEmpty() ? Map.of()
				: Map.of(CONFIG_ENV, configFile(settings).toString());
		return AcpHarnessEnvironment.layered(defaults, ProviderEnvironment.of(settings.provider()), settings);
	}

	private Path configFile(AcpHarnessSettings settings) {
		String configured = settings.runtimeOptions().text("config-file");
		return configured == null ? settings.runtimeHome().resolve(CONFIG_FILE) : Path.of(configured).toAbsolutePath();
	}

}
