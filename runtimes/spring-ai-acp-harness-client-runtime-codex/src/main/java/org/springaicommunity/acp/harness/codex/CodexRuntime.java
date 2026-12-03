package org.springaicommunity.acp.harness.codex;

import java.net.URI;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.ProviderEnvironment;
import org.springaicommunity.acp.harness.config.ProviderSpec;
import org.springaicommunity.acp.harness.config.RuntimeOptions;
import org.springaicommunity.acp.harness.runtime.AcpHarnessEnvironment;
import org.springaicommunity.acp.harness.runtime.AcpHarnessLaunchSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.runtime.Executables;
import org.springaicommunity.acp.harness.runtime.ToolNames;

import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * Runs OpenAI's Codex behind the ACP adapter published as
 * {@code @agentclientprotocol/codex-acp}.
 *
 * <p>
 * Unlike Goose and OpenCode, Codex ships no ACP mode in its own binary; the registry
 * entry distributes an npm package instead, so the default launch is {@code npx}. That is
 * a real cost — the first start pays a download — and an application that would rather
 * not can point {@code spring.ai.acp.harness.runtimes.codex.command} at a locally
 * installed adapter, or have one named by {@value #CLI_PATH_ENV}, as the Codex supply
 * buildpack does.
 *
 * <p>
 * It is the only one of the three that advertises the {@code providers} capability, so a
 * configured provider reaches it through {@code providers/set} rather than an environment
 * variable. It is also the only one that insists on ACP {@code authenticate}: an OpenAI
 * key on its environment is ignored until the client names the {@code api-key} method, so
 * this adapter names it whenever the application configured one. It also splits what
 * other agents call "mode" in two: {@code mode} is the approval policy (read-only, agent,
 * agent-full-access) and {@code collaboration_mode} is plan-versus-build. Both are
 * offered to {@code spring.ai.acp.harness.mode}, approval policy first, and the resolver
 * takes whichever one actually has the requested value.
 *
 * <p>
 * Tier-3 options, under {@code spring.ai.acp.harness.runtimes.codex}:
 *
 * <pre>{@code
 * package: "@agentclientprotocol/codex-acp@2.13.0"   # what npx runs
 * command: /usr/local/bin/codex-acp                  # instead of npx
 * args: [ --verbose ]
 * home: /var/lib/codex                               # CODEX_HOME
 * config-toml: { model_reasoning_effort: high }      # written into CODEX_HOME/config.toml
 * env: { RUST_LOG: warn }
 * }</pre>
 */
public class CodexRuntime implements AcpHarnessRuntime {

	public static final String ID = "codex";

	/**
	 * Pinned rather than floating: an agent that changes under a running application is
	 * not a feature.
	 */
	public static final String DEFAULT_PACKAGE = "@agentclientprotocol/codex-acp@2.13.0";

	/**
	 * The buildpack, or an operator, can name a local codex-acp without touching
	 * application config.
	 */
	public static final String CLI_PATH_ENV = "CODEX_ACP_CLI_PATH";

	/** Codex reads its configuration, and keeps its credentials, under this directory. */
	public static final String HOME_ENV = "CODEX_HOME";

	private static final String CONFIG_FILE = "config.toml";

	/**
	 * The name a bring-your-own endpoint gets in {@code config.toml} when the application
	 * named none.
	 */
	private static final String DEFAULT_PROVIDER_KEY = "acp";

	/** Codex's credential store, which lives in the same directory as its config. */
	private static final String AUTH_FILE = "auth.json";

	/**
	 * The auth method codex-acp offers for an OpenAI key it reads from its own
	 * environment.
	 */
	static final String API_KEY_METHOD = "api-key";

	private static final Logger logger = LoggerFactory.getLogger(CodexRuntime.class);

	/**
	 * A local codex-acp to run instead of fetching the package through npx; null for npx.
	 */
	private final @Nullable String executable;

	public CodexRuntime() {
		this.executable = defaultExecutable();
	}

	public CodexRuntime(String executable) {
		this.executable = Objects.requireNonNull(executable, "executable");
	}

	@Override
	public String id() {
		return ID;
	}

	@Override
	public AcpHarnessLaunchSpec launch(AcpHarnessSettings settings) {
		RuntimeOptions options = settings.runtimeOptions();
		// An application that names a package asked for npx; only the default gives way
		// to a local adapter.
		String configuredPackage = options.text("package");
		String command = options.text("command");
		if (command == null && configuredPackage == null) {
			command = this.executable;
		}

		List<String> args = new ArrayList<>();
		if (command == null) {
			// -y so a first run on a clean machine does not block on npx's install
			// prompt.
			args.add("-y");
			args.add(configuredPackage == null ? DEFAULT_PACKAGE : configuredPackage);
		}
		args.addAll(options.textList("args"));

		return new AcpHarnessLaunchSpec.Stdio(command == null ? "npx" : command, args, environment(settings));
	}

	/**
	 * Writes {@code config.toml}, but only into a home this library owns.
	 *
	 * <p>
	 * Codex keeps {@code auth.json} beside {@code config.toml}, so the two decisions are
	 * one: a relocated {@code CODEX_HOME} is also a relocated credential store. The
	 * ambient home is therefore inherited untouched unless the application asked for
	 * codex-specific config, and it is never written to — overwriting somebody's
	 * {@code ~/.codex/config.toml} from a server process is not a trade worth making for
	 * a convenience.
	 *
	 * <p>
	 * When the home does move, the credentials are linked across. Without that, setting
	 * one innocuous key — {@code config-toml.model_reasoning_effort: low} — makes a
	 * working application fail with "Authentication required", because the new home has
	 * no {@code auth.json}; that is a trap, and it was found by walking into it. A
	 * symbolic link rather than a copy, so the secret stays in one place and stays
	 * current if the user logs in again. On a platform there is no ambient home to link
	 * from and the key arrives through the environment instead, so nothing happens.
	 *
	 * <p>
	 * Nor is anything linked when the application configured an OpenAI key of its own:
	 * that key is the credential, and a developer's {@code codex login} must not quietly
	 * stand in for it. A link left by an earlier run without a key is removed for the
	 * same reason.
	 */
	@Override
	public void provision(AcpHarnessSettings settings) {
		Map<String, Object> config = configFor(settings);
		if (config.isEmpty()) {
			return;
		}
		Path home = managedHome(settings);
		try {
			Files.createDirectories(home);
			Path file = home.resolve(CONFIG_FILE);
			Files.writeString(file, Toml.write(config), StandardCharsets.UTF_8);
			logger.debug("Wrote {} key(s) to {}", config.size(), file);
			if (signsInWithKey(settings)) {
				unlinkCredentials(home);
			}
			else {
				linkCredentials(home);
			}
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Could not write " + CONFIG_FILE + " under " + home, ex);
		}
	}

	/**
	 * What to write into {@code config.toml}: the application's own {@code config-toml}
	 * block, over a description of its endpoint when it configured one.
	 *
	 * <p>
	 * Codex has no environment variable for "talk to this URL instead"; a provider it was
	 * not built knowing about exists only as a {@code [model_providers.*]} table, and the
	 * model that endpoint serves is not in any list Codex advertises. So for a
	 * bring-your-own endpoint the adapter writes both, and only then — against OpenAI
	 * proper the model belongs on the wire, where the protocol can say what was applied.
	 *
	 * <p>
	 * No {@code wire_api}: codex-acp 1.12 removed the completions dialect, and a config
	 * that names it fails to load. The process still starts; it is {@code session/new}
	 * that fails, with "failed to load configuration: {@code wire_api = "chat"} is no
	 * longer supported" once Codex is signed in, and with a misleading "Authentication
	 * required" before, since the provider the config described never took effect
	 * (measured on 1.12.0 and 1.13.0). So the only value left is the default, and writing
	 * a key whose only legal value is the default is a promise to break again when it
	 * moves. This is worth knowing when choosing a runtime for a gateway: Codex now
	 * speaks the Responses API only, so an OpenAI-compatible endpoint that serves
	 * {@code /chat/completions} and nothing else answers its first turn with a 404, and
	 * there is nothing this adapter can configure to change that. goose reaches the same
	 * endpoint over completions.
	 *
	 * <p>
	 * {@code env_key} names the variable {@link #environment} already exports, so the key
	 * itself never reaches the file.
	 *
	 * <p>
	 * Tier 3 is applied last and therefore wins, as everywhere else — including
	 * wholesale, if an application would rather describe its providers itself.
	 */
	private static Map<String, Object> configFor(AcpHarnessSettings settings) {
		Map<String, Object> config = new LinkedHashMap<>(credentialConfig(settings));
		config.putAll(endpointConfig(settings));
		config.putAll(settings.runtimeOptions().section("config-toml"));
		return config;
	}

	/**
	 * Keeps a configured key off the disk.
	 *
	 * <p>
	 * {@code authenticate} with {@code api-key} does not merely use the key: by default
	 * Codex <em>stores</em> it, writing {@code auth.json} into its home. That is why a
	 * key moves the home (writing into the user's {@code ~/.codex} would replace their
	 * own login), and why the store is {@code ephemeral} — measured against codex-acp
	 * 1.12 and 1.13, the key is then held in memory for the life of the process and no
	 * {@code auth.json} appears at all.
	 */
	private static Map<String, Object> credentialConfig(AcpHarnessSettings settings) {
		return signsInWithKey(settings) ? Map.of("cli_auth_credentials_store", "ephemeral") : Map.of();
	}

	/**
	 * Whether Codex is to be signed in with the application's own OpenAI key.
	 *
	 * <p>
	 * Against OpenAI proper only. An endpoint of the application's own is a
	 * {@code model_providers} table whose {@code env_key} Codex reads for itself, and it
	 * needs no sign-in at all — codex-acp reports it as a "Custom model gateway" and
	 * opens sessions straight away.
	 */
	private static boolean signsInWithKey(AcpHarnessSettings settings) {
		ProviderSpec provider = settings.provider();
		return !provider.isByo() && isOpenAiCompatible(provider.findApiType()) && provider.findApiKey() != null;
	}

	private static Map<String, Object> endpointConfig(AcpHarnessSettings settings) {
		ProviderSpec provider = settings.provider();
		// A BYO endpoint is one with a base-url; findApiBase is that url, canonicalised.
		URI base = provider.findApiBase();
		String apiType = provider.findApiType();
		if (base == null || apiType == null || !isOpenAiCompatible(apiType)) {
			return Map.of();
		}
		String id = providerKey(provider);
		Map<String, Object> endpoint = new LinkedHashMap<>();
		endpoint.put("name", id);
		endpoint.put("base_url", base.toString());
		endpoint.put("env_key", ProviderEnvironment.apiKeyVariable(apiType));

		Map<String, Object> config = new LinkedHashMap<>();
		String model = settings.findModel();
		if (model != null) {
			config.put("model", model);
		}
		config.put("model_provider", id);
		config.put("model_providers", Map.of(id, endpoint));
		return config;
	}

	/**
	 * Codex names the table after the provider; an application that did not name one gets
	 * ours.
	 */
	private static String providerKey(ProviderSpec provider) {
		String id = provider.findId();
		return id == null ? DEFAULT_PROVIDER_KEY : id;
	}

	private static boolean isOpenAiCompatible(@Nullable String apiType) {
		return "openai".equalsIgnoreCase(apiType);
	}

	/**
	 * Points the managed home at the credentials the inherited one already holds, if it
	 * has any.
	 */
	private void linkCredentials(Path managedHome) {
		Path inherited = inheritedHome();
		Path source = inherited.resolve(AUTH_FILE);
		Path target = managedHome.resolve(AUTH_FILE);
		if (inherited.equals(managedHome) || !Files.isReadable(source) || Files.exists(target)) {
			return;
		}
		try {
			Files.createSymbolicLink(target, source);
			logger.debug("Linked {} to {}", target, source);
		}
		catch (IOException | UnsupportedOperationException ex) {
			// Not fatal: an environment-supplied key does not need auth.json, and a
			// platform that
			// forbids symlinks is exactly the kind that supplies one.
			logger.debug("Could not link {} into {}; Codex will need credentials from the environment", AUTH_FILE,
					managedHome, ex);
		}
	}

	/**
	 * Removes a link {@link #linkCredentials} made; a real file is somebody's login and
	 * is left alone.
	 */
	private void unlinkCredentials(Path managedHome) throws IOException {
		Path link = managedHome.resolve(AUTH_FILE);
		if (Files.isSymbolicLink(link)) {
			Files.delete(link);
			logger.debug("Removed {}: the configured key is the credential", link);
		}
	}

	private static @Nullable String defaultExecutable() {
		return Executables.fromEnvironment(CLI_PATH_ENV);
	}

	/** Where Codex would look if this adapter did nothing. */
	private static Path inheritedHome() {
		String configured = System.getenv(HOME_ENV);
		return configured == null || configured.isBlank()
				? Path.of(System.getProperty("user.home"), ".codex").toAbsolutePath()
				: Path.of(configured).toAbsolutePath();
	}

	/**
	 * {@code api-key} whenever the application configured an OpenAI key, since without it
	 * Codex refuses every session however the key was delivered. The key itself travels
	 * as {@code OPENAI_API_KEY} on the environment; the method only tells Codex to read
	 * it.
	 */
	@Override
	public @Nullable String authMethod(AcpHarnessSettings settings) {
		return signsInWithKey(settings) ? API_KEY_METHOD : null;
	}

	@Override
	public List<String> configIdsFor(PortableOption option) {
		// Verified against codex-acp 1.12.0 and 1.13.0.
		return switch (option) {
			case MODEL -> List.of("model");
			case MODE -> List.of("mode", "collaboration_mode");
			// No provider config option; the providers capability covers it.
			case PROVIDER -> List.of();
		};
	}

	/**
	 * The provider's credentials are on the process environment whether or not
	 * {@code providers/set} worked, so a provider request is never simply unsupported
	 * here — and for an endpoint of the application's own, {@link #provision} named the
	 * model in {@code config.toml} as well.
	 */
	@Override
	public boolean appliedOutOfBand(PortableOption option, AcpHarnessSettings settings) {
		return switch (option) {
			case PROVIDER -> settings.provider().hasCredentials();
			case MODEL -> !endpointConfig(settings).isEmpty() && settings.findModel() != null;
			case MODE -> false;
		};
	}

	@Override
	public @Nullable String toolNameOf(AcpSchema.@Nullable ToolCallUpdate toolCall) {
		// Codex titles are human prose ("Explored the repository"), so no title fallback.
		return ToolNames.fromRawInput(toolCall);
	}

	/**
	 * {@code CODEX_HOME}, which {@link #inheritedHome} reads: an isolated Codex that lost
	 * it would look for its sign-in somewhere other than where this adapter does.
	 */
	@Override
	public List<String> environmentPassThrough() {
		return List.of(HOME_ENV);
	}

	private Map<String, String> environment(AcpHarnessSettings settings) {
		Path home = homeFor(settings);
		Map<String, String> homeEnv = home == null ? Map.of() : Map.of(HOME_ENV, home.toString());
		return AcpHarnessEnvironment.layered(homeEnv, ProviderEnvironment.of(settings.provider()), settings);
	}

	/**
	 * The home to point Codex at, or null to inherit whatever the process already has.
	 */
	private @Nullable Path homeFor(AcpHarnessSettings settings) {
		boolean relocated = settings.runtimeOptions().text("home") != null || !configFor(settings).isEmpty();
		return relocated ? managedHome(settings) : null;
	}

	private Path managedHome(AcpHarnessSettings settings) {
		String configured = settings.runtimeOptions().text("home");
		return configured == null ? settings.runtimeHome() : Path.of(configured).toAbsolutePath();
	}

}
