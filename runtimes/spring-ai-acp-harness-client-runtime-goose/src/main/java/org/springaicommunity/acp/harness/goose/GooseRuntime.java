package org.springaicommunity.acp.harness.goose;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.session.AcpHarnessSessions;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.ProviderEnvironment;
import org.springaicommunity.acp.harness.config.ProviderSpec;
import org.springaicommunity.acp.harness.config.RuntimeOptions;
import org.springaicommunity.acp.harness.mcp.McpRequestFilter;
import org.springaicommunity.acp.harness.runtime.AcpHarnessEnvironment;
import org.springaicommunity.acp.harness.runtime.AcpHarnessLaunchSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessNotice;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.runtime.Executables;

import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * Runs Goose as an ACP agent, over stdio or over its own WebSocket server.
 *
 * <p>
 * Goose is the reference runtime for this library and the best behaved of the three: a
 * live {@code session/new} advertises config options for provider, model, mode and
 * thinking effort, so provider and model selection go over the wire rather than through
 * environment variables — more portable, and it survives Goose changing its own
 * configuration format.
 *
 * <p>
 * Two things about it the core has to be told. Its {@code provider} option arrives with
 * no {@code category}, so it is only findable by id; and it will <em>accept</em> a model
 * id it has never heard of, which is why {@code ConfigResolver} validates against the
 * advertised values instead of trusting the call to fail.
 *
 * <p>
 * Goose is also the only runtime with a second transport. {@code goose serve} is an ACP
 * server over WebSocket rather than a subprocess on a pipe, which is what the buildpack
 * this library succeeds has always used, and the two differ in more than plumbing: a
 * served agent outlives any one connection, so it is supervised and restarted rather than
 * owned by its transport. Stdio stays the default because every other runtime has only
 * that, and a library whose default behaviour depended on which agent was selected would
 * be the problem it exists to solve.
 *
 * <p>
 * Tier-3 options, under {@code spring.ai.acp.harness.runtimes.goose}:
 *
 * <pre>{@code
 * command: /opt/goose/bin/goose  # instead of GOOSE_CLI_PATH, or goose on the PATH
 * builtins: developer,todo     # --with-builtin, comma-separated or a YAML list
 * env: { GOOSE_DISABLE_KEYRING: "1" }
 * serve:
 *   transport: websocket       # stdio (default) or websocket
 *   host: 127.0.0.1            # loopback unless you mean otherwise
 *   port: 0                    # 0 asks the OS for a free one
 * }</pre>
 */
public class GooseRuntime implements AcpHarnessRuntime {

	/**
	 * The buildpack sets this; a developer machine usually just has {@code goose} on the
	 * PATH.
	 */
	public static final String CLI_PATH_ENV = "GOOSE_CLI_PATH";

	public static final String ID = "goose";

	/**
	 * Goose names an OpenAI-compatible endpoint {@code OPENAI_HOST}, not the
	 * {@code OPENAI_BASE_URL} the derivation rule would produce, and it means scheme,
	 * authority <em>and</em> any path prefix the endpoint is published under — everything
	 * up to the API version. Goose appends the version and the route itself, which is why
	 * the version segment is stripped from the canonical base URL rather than passed on.
	 *
	 * <p>
	 * The route is deliberately left to Goose. It chooses per model — measured against
	 * one endpoint and one process, {@code gpt-5.6-terra} went to {@code /v1/responses}
	 * and {@code deepseek-…} to {@code /v1/chat/completions} — and that choice is better
	 * informed than anything this adapter could make: the Responses API keeps reasoning
	 * items across a turn, which is worth having wherever it exists. Setting
	 * {@code OPENAI_BASE_PATH} here would pin every model to one dialect, so an
	 * application that genuinely needs that pins it itself through the tier-3 {@code env}
	 * block.
	 */
	private static final String OPENAI_HOST = "OPENAI_HOST";

	/** Goose's own names for the provider and model it starts with. */
	private static final String GOOSE_PROVIDER = "GOOSE_PROVIDER";

	private static final String GOOSE_MODEL = "GOOSE_MODEL";

	/**
	 * {@code goose serve} refuses to start without this, which is the behaviour we want.
	 */
	private static final String SECRET_KEY_ENV = "GOOSE_SERVER__SECRET_KEY";

	private static final String SECRET_KEY_HEADER = "X-Secret-Key";

	private static final String SERVE_WEBSOCKET = "websocket";

	/**
	 * goose's own wording for an extension that did not start, with the name and the
	 * reason, up to 1.54.0.
	 *
	 * <p>
	 * The strings in this class that depend on goose's internals rather than its
	 * interface, and they carry no compatibility promise. {@code GooseNoticeTests} pins
	 * them against captured lines and the live contract test catches the day they change
	 * (1.55.0 was such a day); between releases a goose that reworded this goes quiet
	 * again, which is worth knowing and is why the upstream fix — the warning arriving
	 * over ACP — is the one that ends this.
	 */
	private static final Pattern EXTENSION_FAILURE = Pattern.compile("Failed to load extension ([^:]+): (.*)");

	/**
	 * The same event from 1.55.0 on: a fixed message, with the name and the reason in
	 * fields of their own.
	 */
	private static final Pattern EXTENSION_START_FAILURE = Pattern.compile("\"message\":\"failed to start extension\"");

	private static final Pattern EXTENSION_FIELD = Pattern.compile("\"extension\":\"((?:[^\"\\\\]|\\\\.)*)\"");

	private static final Pattern ERROR_FIELD = Pattern.compile("\"error\":\"(.*)");

	private static final String DEFAULT_SERVE_HOST = "127.0.0.1";

	private final String executable;

	public GooseRuntime() {
		this(defaultExecutable());
	}

	public GooseRuntime(String executable) {
		this.executable = executable;
	}

	@Override
	public String id() {
		return ID;
	}

	@Override
	public AcpHarnessLaunchSpec launch(AcpHarnessSettings settings) {
		return isServed(settings) ? serve(settings) : stdio(settings);
	}

	private AcpHarnessLaunchSpec stdio(AcpHarnessSettings settings) {
		List<String> args = new ArrayList<>(List.of("acp"));
		builtins(settings, args);
		return new AcpHarnessLaunchSpec.Stdio(command(settings), args, environment(settings));
	}

	/**
	 * Starts {@code goose serve} on a loopback port and connects to its {@code /acp}
	 * WebSocket.
	 *
	 * <p>
	 * The secret is generated here rather than configured, and that is deliberate: it is
	 * a credential shared between two processes on one machine for the lifetime of one of
	 * them, so there is nothing for an operator to rotate, leak or forget to set. It
	 * reaches the server on its environment and this client on an upgrade header, and
	 * appears in no file and no log — {@code SecretRedactor} covers the case where the
	 * agent prints it back.
	 *
	 * <p>
	 * Port 0 means "ask the OS", which is what an application that only needs the agent
	 * to be reachable from inside the same container should say. Binding a socket to find
	 * a free port and closing it again does leave a window in which something else could
	 * take it; the alternative is a fixed port that fails outright when it is busy, which
	 * is worse for a sidecar nobody chose the port of.
	 */
	private AcpHarnessLaunchSpec serve(AcpHarnessSettings settings) {
		RuntimeOptions options = settings.runtimeOptions();
		String configuredHost = options.text("serve.host");
		String host = configuredHost == null ? DEFAULT_SERVE_HOST : configuredHost;
		int port = port(options.text("serve.port"));
		String secret = newSecret();

		List<String> args = new ArrayList<>(List.of("serve", "--host", host, "--port", String.valueOf(port)));
		builtins(settings, args);

		Map<String, String> env = new LinkedHashMap<>(environment(settings));
		env.put(SECRET_KEY_ENV, secret);

		AcpHarnessLaunchSpec.ManagedProcess process = new AcpHarnessLaunchSpec.ManagedProcess(command(settings), args,
				env, URI.create("http://" + host + ":" + port + "/health"), startupTimeout(options));

		return new AcpHarnessLaunchSpec.WebSocket(URI.create("ws://" + host + ":" + port + "/acp"),
				Map.of(SECRET_KEY_HEADER, secret), process);
	}

	/** The configured port when it is positive, else one the OS hands out. */
	private static int port(@Nullable String configured) {
		int port = configured == null ? 0 : Integer.parseInt(configured);
		return port > 0 ? port : freePort();
	}

	private static Duration startupTimeout(RuntimeOptions options) {
		String configured = options.text("serve.startup-timeout");
		return configured == null ? AcpHarnessLaunchSpec.ManagedProcess.DEFAULT_STARTUP_TIMEOUT
				: Duration.parse(configured);
	}

	/** Whether tier 3 asked for the served transport. */
	private static boolean isServed(AcpHarnessSettings settings) {
		return SERVE_WEBSOCKET.equalsIgnoreCase(settings.runtimeOptions().text("serve.transport"));
	}

	/** Goose's builtin extensions are a runtime-specific concern: tier 3, not tier 1. */
	private static void builtins(AcpHarnessSettings settings, List<String> args) {
		settings.runtimeOptions().textList("builtins").forEach(name -> {
			args.add("--with-builtin");
			args.add(name);
		});
	}

	private static int freePort() {
		try (ServerSocket socket = new ServerSocket(0)) {
			return socket.getLocalPort();
		}
		catch (IOException ex) {
			throw new IllegalStateException("Could not allocate a port for 'goose serve'", ex);
		}
	}

	private static String newSecret() {
		byte[] bytes = new byte[32];
		new SecureRandom().nextBytes(bytes);
		return HexFormat.of().formatHex(bytes);
	}

	/**
	 * ACP's {@code name}, then goose's own {@code _meta.goose.toolCall.toolName}, then
	 * the title.
	 *
	 * <p>
	 * Goose 1.64 has the {@code _meta} on the {@code tool_call} it announces before
	 * asking, which is what this reads, and not on the permission request. A subagent's
	 * request comes under an id of its own, so it has only the title, which goose builds
	 * from the tool's name: {@code "shell"}, or {@code "shell · ls"} for a call with a
	 * telling argument. The arguments can only add to that prefix, never replace it, so
	 * no call can be made to read as another tool.
	 */
	@Override
	public @Nullable String toolNameOf(AcpSchema.@Nullable ToolCallUpdate toolCall) {
		String name = AcpHarnessRuntime.super.toolNameOf(toolCall);
		if (name != null || toolCall == null) {
			return name;
		}
		String fromMeta = TodoPlan.toolName(toolCall.meta());
		return fromMeta != null ? fromMeta : toolCall.title();
	}

	/**
	 * Goose's {@code todo} extension is its plan, kept as a tool: each write arrives as a
	 * tool call carrying the whole list, and never as an ACP {@code plan} update. See
	 * {@link TodoPlan}.
	 */
	@Override
	public @Nullable List<AcpSchema.PlanEntry> planOf(AcpSchema.ToolCall toolCall) {
		return TodoPlan.of(toolCall);
	}

	/**
	 * Where goose writes its own log.
	 *
	 * <p>
	 * Measured against 1.51.0 on both transports:
	 * {@code $XDG_STATE_HOME/goose/logs/cli/<date>/} — {@code goose serve} uses the same
	 * {@code cli} subdirectory as {@code goose acp} — with {@code ~/.local/state}
	 * standing in when {@code XDG_STATE_HOME} is unset.
	 *
	 * <p>
	 * This deliberately <em>reads</em> the location rather than choosing one. Pointing
	 * {@code XDG_STATE_HOME} at {@link AcpHarnessSettings#runtimeHome()} would make the
	 * path certain and would also move goose's session storage, which lives under the
	 * same root — an ephemeral per-client directory would quietly break
	 * {@code session/load} and {@code session/resume} across restarts. Trading one silent
	 * failure for another is not a fix. A deployment that puts the log somewhere else
	 * says so with the tier-3 {@code log-dir}.
	 *
	 * @see #noticeOf(String)
	 */
	@Override
	public Path logDirectory(AcpHarnessSettings settings) {
		String configured = settings.runtimeOptions().text("log-dir");
		if (configured != null) {
			return Paths.get(configured).toAbsolutePath();
		}
		String state = System.getenv("XDG_STATE_HOME");
		Path root = state == null || state.isBlank() ? Paths.get(System.getProperty("user.home"), ".local", "state")
				: Paths.get(state);
		return root.resolve("goose").resolve("logs").toAbsolutePath();
	}

	/**
	 * Reads the one thing in that log a client cannot learn any other way.
	 *
	 * <p>
	 * goose logs JSON lines. An extension it could not start produces, at WARN, from
	 * {@code goose::agents::agent} up to 1.54.0:
	 *
	 * <pre>{@code
	 * {"timestamp":"…","level":"WARN","fields":{"message":
	 *     "Failed to load extension finops-mcp: failed to initialize MCP client: …"}}
	 * }</pre>
	 *
	 * <p>
	 * and from {@code goose::agents::extension_manager} since 1.55.0:
	 *
	 * <pre>{@code
	 * {"timestamp":"…","level":"WARN","fields":{"message":"failed to start extension",
	 *     "extension":"finops-mcp","error":"failed to initialize MCP client: …"}}
	 * }</pre>
	 *
	 * <p>
	 * and nothing at all on stdout, on stderr, or over ACP — the session opens normally
	 * and the model simply has no tools. Matched on the wording rather than parsed as
	 * JSON, because the interesting part is one sentence and a brittle dependency on one
	 * field's path buys nothing over a brittle dependency on one sentence's wording.
	 *
	 * <p>
	 * Only this line is reported. goose's log carries plenty else that is none of a
	 * client's business, and an adapter that forwarded it all would bury the warning it
	 * exists to surface.
	 */
	@Override
	public @Nullable AcpHarnessNotice noticeOf(@Nullable String logLine) {
		if (logLine == null) {
			return null;
		}
		Matcher matcher = EXTENSION_FAILURE.matcher(logLine);
		if (matcher.find()) {
			return notice(matcher.group(1).strip(), matcher.group(2));
		}
		if (!EXTENSION_START_FAILURE.matcher(logLine).find()) {
			return null;
		}
		Matcher extension = EXTENSION_FIELD.matcher(logLine);
		Matcher error = ERROR_FIELD.matcher(logLine);
		if (!extension.find() || !error.find()) {
			return null;
		}
		return notice(unescape(extension.group(1)), error.group(1));
	}

	private static AcpHarnessNotice notice(String name, String rest) {
		String detail = unescape(untilEndOfMessage(rest));
		return AcpHarnessNotice.warning(name, "could not load MCP server '" + name + "': " + detail);
	}

	/**
	 * The message (or, since 1.55.0, the error field) without the rest of the JSON record
	 * around it.
	 *
	 * <p>
	 * It is a JSON string, so it ends at the first quote the agent did not escape —
	 * whether what follows is another field or the end of the line.
	 */
	private static String untilEndOfMessage(String rest) {
		for (int i = 0; i < rest.length(); i++) {
			char character = rest.charAt(i);
			if (character == '\\') {
				i++;
			}
			else if (character == '"') {
				return rest.substring(0, i);
			}
		}
		return rest;
	}

	private static String unescape(String text) {
		return text.replace("\\\"", "\"").replace("\\n", " ").replace("\\\\", "\\").strip();
	}

	/**
	 * The {@code server/discover} workaround, when the application asks for it with the
	 * tier-3 {@code mcp.answer-discover: true}. See {@link DiscoverProbeFilter} for the
	 * failure it hides and why it is not on by default.
	 */
	@Override
	public List<McpRequestFilter> mcpRequestFilters(AcpHarnessSettings settings) {
		boolean answer = Boolean.parseBoolean(settings.runtimeOptions().text("mcp.answer-discover"));
		return answer ? List.of(new DiscoverProbeFilter()) : List.of();
	}

	@Override
	public List<String> configIdsFor(PortableOption option) {
		// Verified against goose 1.51.0: session/new advertises exactly these ids.
		return switch (option) {
			case MODEL -> List.of("model");
			case PROVIDER -> List.of("provider");
			case MODE -> List.of("mode");
		};
	}

	/**
	 * Goose answers {@code session/fork}, during a turn as well as between them, and does
	 * not list it among its capabilities. Measured against 1.64.0.
	 */
	@Override
	public Set<AcpHarnessSessions.Operation> unadvertisedOperations() {
		return Set.of(AcpHarnessSessions.Operation.FORK);
	}

	/**
	 * Goose's provider option carries no category, so the portable {@code provider}
	 * category would never match it and could only match something else. Better to have
	 * no fallback than a wrong one.
	 */
	@Override
	public List<String> configCategoriesFor(PortableOption option) {
		return option == PortableOption.PROVIDER ? List.of() : AcpHarnessRuntime.super.configCategoriesFor(option);
	}

	/**
	 * Goose reads its configuration from {@code GOOSE_*} (provider, model, mode, a
	 * platform's own defaults), so an isolated Goose keeps them. {@code XDG_STATE_HOME},
	 * which {@link #logDirectory} reads, is in the baseline.
	 */
	@Override
	public List<String> environmentPassThrough() {
		return List.of("GOOSE_*");
	}

	/**
	 * The environment Goose starts with: the hardening defaults, then the provider's
	 * credentials, then tier 3. See {@link AcpHarnessEnvironment}.
	 */
	private Map<String, String> environment(AcpHarnessSettings settings) {
		// TAS containers have no durable desktop keyring, and telemetry from a
		// server-side agent is not the operator's to send.
		Map<String, String> hardening = new LinkedHashMap<>();
		hardening.put("GOOSE_DISABLE_KEYRING", "1");
		hardening.put("GOOSE_TELEMETRY_ENABLED", "false");
		return AcpHarnessEnvironment.layered(hardening, providerEnvironment(settings), settings);
	}

	/**
	 * The provider's credentials in Goose's spelling, and — for an endpoint of the
	 * application's own — the provider and model to start with.
	 *
	 * <p>
	 * The second half is only done for a bring-your-own endpoint, and that restriction is
	 * the whole design. Against a vendor the agent knows, the model belongs on the wire,
	 * where the protocol can report what was applied and {@code ConfigResolver} can tell
	 * a typo from a model; forcing {@code GOOSE_MODEL} there would replace a checked
	 * answer with an unchecked one. Against a private endpoint there is nothing to check
	 * it against but the endpoint, whose catalogue Goose populates asynchronously after
	 * the provider is set — so a session opened in the first moments of a process can be
	 * told a model it serves does not exist. Naming it at launch is what makes the first
	 * turn behave like the tenth.
	 */
	private Map<String, String> providerEnvironment(AcpHarnessSettings settings) {
		ProviderSpec provider = settings.provider();
		Map<String, String> env = new LinkedHashMap<>(ProviderEnvironment.of(provider));

		URI base = provider.findApiBase();
		String apiType = provider.findApiType();
		if (base != null && apiType != null && isOpenAiCompatible(apiType)) {
			env.remove(ProviderEnvironment.baseUrlVariable(apiType));
			env.put(OPENAI_HOST, endpoint(base));
		}

		if (provider.isByo()) {
			String id = providerName(provider);
			if (id != null) {
				env.put(GOOSE_PROVIDER, id);
			}
			String model = settings.findModel();
			if (model != null) {
				env.put(GOOSE_MODEL, model);
			}
		}
		return env;
	}

	/** The api type, else the provider id, else null: what Goose calls the provider. */
	private static @Nullable String providerName(ProviderSpec provider) {
		String apiType = provider.findApiType();
		return apiType != null ? apiType : provider.findId();
	}

	/**
	 * The canonical base URL without its version segment: scheme, authority, and whatever
	 * path prefix the endpoint is published under, which is the whole of what Goose wants
	 * to be told.
	 */
	private static String endpoint(URI base) {
		String text = base.toString();
		String path = base.getRawPath() == null ? "" : base.getRawPath();
		String prefix = path.lastIndexOf('/') <= 0 ? "" : path.substring(0, path.lastIndexOf('/'));
		return text.substring(0, text.length() - path.length()) + prefix;
	}

	private static boolean isOpenAiCompatible(String apiType) {
		return "openai".equalsIgnoreCase(apiType);
	}

	/**
	 * What {@link #providerEnvironment} already carried, declared so the resolver can
	 * price it.
	 *
	 * <p>
	 * Kept in step with that method rather than restating its conditions: a runtime that
	 * claims more here than it sets there turns {@code on-unsupported: fail} into a lie,
	 * which is what {@code AcpHarnessRuntimeContract} checks.
	 */
	@Override
	public boolean appliedOutOfBand(PortableOption option, AcpHarnessSettings settings) {
		ProviderSpec provider = settings.provider();
		return switch (option) {
			case MODEL -> provider.isByo() && settings.findModel() != null;
			case PROVIDER -> provider.isByo() && providerName(provider) != null;
			case MODE -> false;
		};
	}

	/**
	 * The application's {@code command}, ahead of what the environment or the PATH
	 * supplies, as for OpenCode and Codex.
	 */
	private String command(AcpHarnessSettings settings) {
		String configured = settings.runtimeOptions().text("command");
		return configured == null ? executable : configured;
	}

	/** Prefers the explicit path the buildpack exports, then falls back to the PATH. */
	private static String defaultExecutable() {
		String configured = Executables.fromEnvironment(CLI_PATH_ENV);
		return configured == null ? "goose" : configured;
	}

}
