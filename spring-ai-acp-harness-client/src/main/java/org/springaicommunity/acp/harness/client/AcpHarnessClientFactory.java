package org.springaicommunity.acp.harness.client;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.EnvironmentSettings;
import org.springaicommunity.acp.harness.permission.AnnouncedToolCalls;
import org.springaicommunity.acp.harness.permission.PendingPermissions;
import org.springaicommunity.acp.harness.permission.PermissionPolicy;
import org.springaicommunity.acp.harness.observation.AcpHarnessObservations;
import org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher;
import org.springaicommunity.acp.harness.process.AcpHarnessProcessSupervisor;
import org.springaicommunity.acp.harness.protocol.AcpProtocol;
import org.springaicommunity.acp.harness.runtime.AcpHarnessLaunchSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.runtime.Executables;
import org.springaicommunity.acp.harness.session.SessionRegistry;
import org.springaicommunity.acp.harness.skill.SkillInstaller;
import org.springaicommunity.acp.harness.transport.SupervisedWebSocketTransport;
import org.springaicommunity.acp.harness.transport.UnadvertisedOperationsTransport;
import org.springaicommunity.acp.harness.workspace.WorkspaceFileSystem;
import org.springaicommunity.acp.harness.workspace.WorkspaceTerminals;
import org.springaicommunity.acp.harness.turn.SessionUpdateRouter;

import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.client.AcpClient;
import com.agentclientprotocol.sdk.client.transport.StdioAcpClientTransport;
import com.agentclientprotocol.sdk.error.AcpVersionException;
import com.agentclientprotocol.sdk.spec.AcpClientTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Mono;

/**
 * Starts an agent and hands back a connected {@link AcpHarnessClient}.
 *
 * <p>
 * The client capabilities declared here follow the settings, and default to lending the
 * agent nothing. This library runs server-side, where an agent asking to read a file or
 * open a terminal is asking a process with no human supervising it. What is not lent is
 * declared unsupported rather than advertised and then refused — an agent that knows it
 * cannot read files plans differently from one that discovers it mid-turn — and the
 * handler for a capability is registered only when that capability is on, so there is one
 * source of truth rather than two that can disagree.
 *
 * <p>
 * Nothing here names a runtime. Everything vendor-specific is behind
 * {@link AcpHarnessRuntime}: what to launch, what to write before launching, and what the
 * agent calls the options a client may set. Skills need no adapter: every runtime reads
 * them from the workspace, so they are installed here.
 */
public final class AcpHarnessClientFactory {

	private static final Logger logger = LoggerFactory.getLogger(AcpHarnessClientFactory.class);

	private static final String CLIENT_NAME = "spring-ai-acp-harness-client";

	private AcpHarnessClientFactory() {
	}

	/** Provisions, launches and connects the runtime named by {@code settings}. */
	public static AcpHarnessClient create(AcpHarnessRuntime runtime, AcpHarnessSettings settings) {
		return create(runtime, settings, AcpHarnessObservations.NONE);
	}

	/** Same, with every turn this client runs reported to {@code observations}. */
	public static AcpHarnessClient create(AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AcpHarnessObservations observations) {
		// Before the agent starts, because agents read their skills at startup, and here
		// rather than in
		// an adapter, because every runtime reads them from the same place.
		SkillInstaller.installOnce(settings);
		runtime.provision(settings);

		AcpHarnessDiagnostics diagnostics = new AcpHarnessDiagnostics();
		AcpHarnessLaunchSpec launch = runtime.launch(settings);
		requireLaunchable(runtime, launch);
		return switch (launch) {
			case AcpHarnessLaunchSpec.Stdio stdio -> connect(runtime, settings,
					new Launched(stdioTransport(stdio, agentEnvironment(runtime, settings), diagnostics), diagnostics,
							Liveness.unknowable(), () -> {
							}, logWatcher(runtime, settings)),
					observations);
			case AcpHarnessLaunchSpec.WebSocket served ->
				connectServed(runtime, settings, served, diagnostics, observations);
		};
	}

	/**
	 * Refuses, before anything is started, a command this JVM could not run.
	 *
	 * <p>
	 * Left to process start, a missing program fails inside the SDK's transport as
	 * "Cannot run program" wrapped in "Failed to initialize", which names neither the
	 * property that would fix it nor the usual reason. That reason is nearly always the
	 * same: an IDE started from the Dock, Finder or a desktop menu has the login
	 * session's {@code PATH}, not the one the developer's shell startup files build, so
	 * {@code npx} or {@code goose} works in a terminal and not in a test run from the
	 * IDE.
	 */
	private static void requireLaunchable(AcpHarnessRuntime runtime, AcpHarnessLaunchSpec launch) {
		String command = switch (launch) {
			case AcpHarnessLaunchSpec.Stdio stdio -> stdio.command();
			case AcpHarnessLaunchSpec.WebSocket served -> {
				AcpHarnessLaunchSpec.ManagedProcess process = served.process();
				yield process == null ? null : process.command();
			}
		};
		if (command == null || Executables.isLaunchable(command)) {
			return;
		}
		String property = "spring.ai.acp.harness.runtimes." + runtime.id() + ".command";
		if (command.indexOf('/') >= 0) {
			throw new AcpHarnessClientException("Runtime '" + runtime.id() + "' starts '" + command
					+ "', which is not an executable file; check " + property);
		}
		throw new AcpHarnessClientException("Runtime '" + runtime.id() + "' starts '" + command
				+ "', which is not on this JVM's PATH. Set " + property
				+ " to the agent's full path, or start the JVM with that directory on its PATH: an IDE launched"
				+ " from the Dock, Finder or a desktop menu does not read shell startup files such as ~/.zshenv"
				+ " or ~/.bashrc");
	}

	/**
	 * Starts watching the agent's own log, if this client started the agent and the
	 * adapter knows where the log is.
	 *
	 * <p>
	 * Both conditions matter. An adapter that reports no log directory is the normal case
	 * — every runtime but Goose today — and a client that attached to an agent somebody
	 * else launched cannot know what environment that process has, so it would be tailing
	 * a guess. The watcher exists at all because of what the protocol leaves out: an MCP
	 * server the agent could not load is reported nowhere on the wire, and on goose
	 * 1.51.0 nowhere on stdout or stderr either.
	 */
	private static @Nullable AcpHarnessLogWatcher logWatcher(AcpHarnessRuntime runtime, AcpHarnessSettings settings) {
		Path directory = runtime.logDirectory(settings);
		if (directory == null) {
			return null;
		}
		AcpHarnessLogWatcher watcher = new AcpHarnessLogWatcher(directory, runtime::noticeOf);
		watcher.start();
		logger.debug("Watching {} for {}'s own diagnostics", directory, runtime.id());
		return watcher;
	}

	/**
	 * Starts the agent's server if this library owns it, then connects over a WebSocket.
	 *
	 * <p>
	 * The order is the point. A served agent that rejects its configuration exits about a
	 * second after it is spawned, so connecting first would produce "connection refused"
	 * for a problem the process already explained on its own output;
	 * {@link AcpHarnessProcessSupervisor} waits for readiness and reports what the agent
	 * said instead.
	 */
	private static AcpHarnessClient connectServed(AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AcpHarnessLaunchSpec.WebSocket served, AcpHarnessDiagnostics diagnostics,
			AcpHarnessObservations observations) {
		AcpHarnessProcessSupervisor supervisor = served.process() == null ? null : new AcpHarnessProcessSupervisor(
				runtime.id(), served.process(), settings.pool().maxRestarts(), agentEnvironment(runtime, settings));
		AcpHarnessLogWatcher watcher = null;
		SupervisedWebSocketTransport transport = null;
		Launched launched = null;
		try {
			if (supervisor != null) {
				supervisor.start();
			}
			// Only a server this library started has an environment it knows, and
			// therefore a log it can find; an attached one is somebody else's process.
			watcher = supervisor == null ? null : logWatcher(runtime, settings);
			transport = new SupervisedWebSocketTransport(served.uri(), served.headers());
			AtomicBoolean connected = new AtomicBoolean(true);
			transport.onDisconnect(() -> connected.set(false));
			// A restarted server is a new process behind the same address: this
			// connection is stale whatever the socket thinks, and the pool should replace
			// the client rather than reuse it.
			if (supervisor != null) {
				supervisor.addRestartListener(() -> connected.set(false));
			}
			Liveness liveness = new Liveness(true,
					() -> connected.get() && (supervisor == null || supervisor.isHealthy()));
			Runnable onClose = supervisor == null ? () -> {
			} : supervisor::close;
			launched = new Launched(transport, diagnostics, liveness, onClose, watcher);
			return connect(runtime, settings, launched, observations);
		}
		catch (RuntimeException ex) {
			// Nothing else knows what was created here. A failed construction must not
			// leave a supervisor, a transport or a log watcher behind for a client that
			// was never handed out.
			closeQuietly(transport);
			if (launched != null) {
				launched.close();
			}
			else {
				closeQuietly(watcher);
				if (supervisor != null) {
					supervisor.close();
				}
			}
			throw ex;
		}
	}

	/**
	 * An agent this client can reach, and what to release when it is done with it.
	 *
	 * @param diagnostics the agent's stderr, for a failed handshake to quote
	 * @param onClose stops whatever was started to reach the agent, such as a supervised
	 * server
	 * @param watcher the agent's own log, or null when there is none to watch
	 */
	private record Launched(AcpClientTransport transport, AcpHarnessDiagnostics diagnostics, Liveness liveness,
			Runnable onClose, @Nullable AcpHarnessLogWatcher watcher) {

		/** An agent somebody else started, which this client cannot see the health of. */
		static Launched attached(AcpClientTransport transport, @Nullable AcpHarnessLogWatcher watcher) {
			return new Launched(transport, new AcpHarnessDiagnostics(), Liveness.unknowable(), () -> {
			}, watcher);
		}

		void close() {
			closeQuietly(watcher);
			onClose.run();
		}

	}

	/**
	 * Whether this connection can say if it is still usable, and the answer if it can.
	 *
	 * <p>
	 * Split in two because "yes" and "I cannot tell" are different facts and a pool that
	 * confused them would either never replace a dead agent or replace a healthy one. A
	 * stdio connection genuinely cannot tell: {@code StdioAcpClientTransport} owns the
	 * child process in a private field, never reports a transport exception to the
	 * handler it accepts, and exposes no liveness of any kind, so the only evidence of a
	 * dead agent is a request that does not come back. A served agent has a socket that
	 * closes and a supervisor that watches the process.
	 */
	private record Liveness(boolean knowable, BooleanSupplier alive) {

		static Liveness unknowable() {
			return new Liveness(false, () -> true);
		}
	}

	/**
	 * Connects to an agent already reachable over {@code launched}.
	 *
	 * <p>
	 * The seam between starting an agent and talking to one. A test drives a client over
	 * an in-memory transport through here, and it is where a runtime that attaches to
	 * something it did not spawn — an agent on a WebSocket, a sidecar — will come in.
	 */
	public static AcpHarnessClient connect(AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AcpClientTransport launched) {
		return connect(runtime, settings, launched, AcpHarnessObservations.NONE);
	}

	/** Same, reporting turns to {@code observations}. */
	public static AcpHarnessClient connect(AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AcpClientTransport launched, AcpHarnessObservations observations) {
		return connect(runtime, settings, launched, observations, null);
	}

	/**
	 * Same, also watching a log that belongs to the agent on the other end of
	 * {@code launched}.
	 *
	 * <p>
	 * Separate from {@link #create} because there the rule can be enforced — this library
	 * started the process, so it knows the environment and therefore the path. Here the
	 * caller is asserting that the watcher belongs to this agent, which only a caller
	 * that knows both can do. The watcher is closed with the client.
	 * @param watcher the agent's own log, or null when there is none to watch
	 */
	public static AcpHarnessClient connect(AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AcpClientTransport launched, AcpHarnessObservations observations, @Nullable AcpHarnessLogWatcher watcher) {
		return connect(runtime, settings, Launched.attached(launched, watcher), observations);
	}

	private static AcpHarnessClient connect(AcpHarnessRuntime runtime, AcpHarnessSettings settings, Launched launched,
			AcpHarnessObservations observations) {
		SessionUpdateRouter router = new SessionUpdateRouter();
		PendingPermissions permissions = new PendingPermissions();
		AnnouncedToolCalls announced = new AnnouncedToolCalls();

		WorkspaceFileSystem files = new WorkspaceFileSystem(settings.workspace(), settings.filesystem());
		WorkspaceTerminals terminals = new WorkspaceTerminals(files.jail(), settings.terminal(),
				agentEnvironment(runtime, settings));

		// requestTimeout does not bound session/prompt: a turn enforces its own timeout,
		// which may be longer or shorter than this one.
		AcpClient.AsyncSpec spec = AcpClient.async(completed(launched.transport(), runtime))
			.requestTimeout(settings.timeout())
			.clientCapabilities(capabilities(settings))
			.clientInfo(new AcpSchema.Implementation(CLIENT_NAME, version()))
			// An update kind newer than the SDK arrives as UnknownSessionUpdate, which
			// the event mapper drops.
			.sessionUpdateHandler(notification -> {
				announced.observe(notification);
				router.accept(notification);
				return Mono.empty();
			})
			.requestPermissionHandler(
					request -> handlePermission(runtime, settings.permissions(), permissions, announced, request));

		if (settings.filesystem().read()) {
			spec = spec.readTextFileHandler(files::read);
		}
		if (settings.filesystem().write()) {
			spec = spec.writeTextFileHandler(files::write);
		}
		if (settings.terminal().enabled()) {
			spec = spec.createTerminalHandler(terminals::create)
				.terminalOutputHandler(terminals::output)
				.waitForTerminalExitHandler(terminals::waitForExit)
				.killTerminalHandler(terminals::kill)
				.releaseTerminalHandler(terminals::release);
		}

		AcpAsyncClient acp = spec.build();

		// What the client releases when it closes, after closing the connection itself.
		Runnable release = () -> {
			terminals.close();
			launched.close();
		};
		Handshake handshake;
		try {
			handshake = handshake(acp, runtime, settings, launched.diagnostics());
		}
		catch (RuntimeException ex) {
			closeQuietly(acp);
			release.run();
			throw ex;
		}

		Liveness liveness = launched.liveness();
		DefaultAcpHarnessClient client = new DefaultAcpHarnessClient(acp, runtime, settings, new SessionRegistry(),
				router, handshake.initialized(), handshake.protocolVersion(), observations,
				liveness.knowable() ? liveness.alive() : null, release);
		client.watch(launched.watcher());
		client.permissions(permissions);
		return client;
	}

	private static AcpClientTransport completed(AcpClientTransport transport, AcpHarnessRuntime runtime) {
		return runtime.unadvertisedOperations().isEmpty() ? transport
				: new UnadvertisedOperationsTransport(transport, runtime.unadvertisedOperations());
	}

	/**
	 * What {@code initialize} established: the agent's answer, and the version agreed.
	 */
	private record Handshake(AcpSchema.InitializeResponse initialized, int protocolVersion) {
	}

	/**
	 * Initializes, agrees a protocol version and signs in: everything that happens once
	 * per connection before the first session.
	 */
	private static Handshake handshake(AcpAsyncClient acp, AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AcpHarnessDiagnostics diagnostics) {
		AcpSchema.InitializeResponse initialized;
		int offered = settings.protocol().maxVersion();
		try {
			// The capabilities and client info sent are the builder's.
			initialized = acp.initialize(offered, null).block(settings.timeout());
			if (initialized == null) {
				throw new AcpHarnessClientException("Agent '" + runtime.id() + "' did not complete initialization");
			}
		}
		catch (RuntimeException ex) {
			// acp-core 0.81+ refuses, inside initialize, an answer in a version it does
			// not
			// speak, and closes the connection. Worded as this library words its own
			// refusal, rather than buried under "failed to initialize".
			AcpVersionException refused = versionRefusal(ex);
			if (refused != null) {
				throw AcpProtocol.refusedBySdk(runtime.id(), offered, refused.getAgentVersion());
			}
			// Collected here, before the caller closes anything: closing disposes the
			// scheduler that delivers the agent's stderr, so a complaint still in flight
			// is lost the moment the transport goes down.
			throw new AcpHarnessClientException(
					"Failed to initialize runtime '" + runtime.id() + "'" + diagnostics.settledSummary(), ex);
		}

		// Outside the catch on purpose. A version nobody can speak is a handshake that
		// succeeded and produced something unusable, not a handshake that failed, and
		// wrapping it in "failed to initialize" would bury the one sentence that says
		// what
		// to change. Reconciled rather than read, because goose 1.51 answers whatever
		// version it is offered — see AcpProtocol.
		int protocolVersion = AcpProtocol.negotiated(runtime.id(), offered, initialized.protocolVersion(),
				settings.protocol().strict());
		logger.info("Connected to {} {} over ACP v{}",
				initialized.agentInfo() == null ? runtime.id() : initialized.agentInfo().name(),
				initialized.agentInfo() == null ? "" : initialized.agentInfo().version(), protocolVersion);

		authenticate(acp, runtime, settings, initialized, diagnostics);
		return new Handshake(initialized, protocolVersion);
	}

	private static @Nullable AcpVersionException versionRefusal(Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof AcpVersionException refused) {
				return refused;
			}
		}
		return null;
	}

	/**
	 * Signs the agent in with the method its adapter named, before anything asks it for a
	 * session.
	 *
	 * <p>
	 * Once per connection rather than per session, because that is what ACP scopes it to.
	 * A method the agent did not offer is skipped with a warning rather than sent: the
	 * agent may well be signed in some other way, and if it is not, its own
	 * "Authentication required" on {@code session/new} says so. A method it offered and
	 * then refused is a startup failure — the credentials are wrong, and every session
	 * would fail the same way.
	 */
	private static void authenticate(AcpAsyncClient acp, AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AcpSchema.InitializeResponse initialized, AcpHarnessDiagnostics diagnostics) {
		String method = runtime.authMethod(settings);
		if (method == null) {
			return;
		}
		List<String> offered = initialized.authMethods() == null ? List.of()
				: initialized.authMethods().stream().map(AcpSchema.AuthMethod::id).toList();
		if (!offered.contains(method)) {
			logger.warn("Runtime '{}' wants to authenticate with '{}', but the agent offers only {}; not sending it",
					runtime.id(), method, offered);
			return;
		}
		try {
			acp.authenticate(new AcpSchema.AuthenticateRequest(method)).block(settings.timeout());
			logger.debug("Authenticated {} with '{}'", runtime.id(), method);
		}
		catch (RuntimeException ex) {
			throw new AcpHarnessClientException("Runtime '" + runtime.id() + "' refused authentication with '" + method
					+ "'" + diagnostics.settledSummary(), ex);
		}
	}

	/**
	 * How much of this JVM's environment the agent, and every command it runs here, may
	 * see: the application's setting, plus the variables the adapter says are the agent's
	 * own.
	 */
	private static EnvironmentSettings agentEnvironment(AcpHarnessRuntime runtime, AcpHarnessSettings settings) {
		return settings.environment().withPassThrough(runtime.environmentPassThrough());
	}

	private static AcpClientTransport stdioTransport(AcpHarnessLaunchSpec.Stdio stdio, EnvironmentSettings environment,
			AcpHarnessDiagnostics diagnostics) {
		StdioAcpClientTransport transport = new StdioAcpClientTransport(stdio.toAgentParameters(environment));
		// An undrained stderr pipe eventually blocks the child process.
		transport.setStdErrorHandler(line -> {
			diagnostics.record(line);
			logger.debug("[agent] {}", line);
		});
		return transport;
	}

	/**
	 * Keeps the agent's last few lines of stderr, so a failed handshake can say why.
	 *
	 * <p>
	 * Worth the class. When an agent refuses to start, the reason is on its stderr and
	 * nowhere else — "Configuration is invalid … Expected \"manual\" | \"auto\" |
	 * \"disabled\", got false", or "Authentication required" — while the protocol failure
	 * this library sees is a handshake that never completed. Logging stderr at debug and
	 * then reporting only the handshake leaves an operator with a message that names the
	 * runtime and nothing else, for a problem that is entirely explicable. Bounded
	 * because an agent that fails noisily should not put its whole log in an exception
	 * message.
	 */
	private static final class AcpHarnessDiagnostics {

		private static final int KEPT_LINES = 10;

		/** How long to let a failing agent finish explaining itself. */
		private static final Duration SETTLE = Duration.ofMillis(500);

		/** Agents colour their errors for a terminal; an exception message is not one. */
		private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;]*[a-zA-Z]");

		private final Deque<String> lines = new ConcurrentLinkedDeque<>();

		private void record(String line) {
			if (line == null || line.isBlank()) {
				return;
			}
			String plain = ANSI.matcher(line).replaceAll("").strip();
			if (plain.isEmpty()) {
				return;
			}
			lines.addLast(plain);
			while (lines.size() > KEPT_LINES) {
				lines.pollFirst();
			}
		}

		/**
		 * The agent's complaint, waiting briefly for it to arrive.
		 *
		 * <p>
		 * The SDK drains the child's stderr on its own scheduler, so whether a line
		 * written microseconds before the process died has been dispatched by the time
		 * the handshake gives up is a race — and one that resolves the wrong way often
		 * enough to matter, since the whole point is to have the explanation when things
		 * go wrong. Waiting costs nothing here: this path has already failed and is about
		 * to throw. An agent that said nothing costs the full half second, once, on the
		 * way to an error.
		 */
		private String settledSummary() {
			long deadline = System.nanoTime() + SETTLE.toNanos();
			while (lines.isEmpty() && System.nanoTime() < deadline) {
				Thread.onSpinWait();
			}
			return lines.isEmpty() ? "" : "; the agent reported: " + String.join(" | ", lines);
		}

	}

	/**
	 * Answers a {@code session/request_permission}. An unanswered request stalls the turn
	 * forever, so this must produce an outcome for every request, including one the
	 * policy declines to choose for.
	 */
	private static Mono<AcpSchema.RequestPermissionResponse> handlePermission(AcpHarnessRuntime runtime,
			PermissionPolicy policy, PendingPermissions pending, AnnouncedToolCalls announced,
			AcpSchema.RequestPermissionRequest request) {
		String toolName = runtime.toolNameOf(announced.complete(request));
		// Tracked by session, so that a turn ending early answers it cancelled rather
		// than leaving a person deciding a question nobody will act on.
		return pending.decide(request.sessionId(), () -> policy.decide(request, toolName))
			.doOnNext(
					response -> logger.debug("Permission for tool {} -> {}", toolName == null ? "(unknown)" : toolName,
							response.outcome() instanceof AcpSchema.PermissionSelected selected ? selected.optionId()
									: "cancelled"));
	}

	/**
	 * What this client offers the agent, which is nothing unless the application said
	 * otherwise.
	 *
	 * <p>
	 * Set explicitly rather than derived from the handlers registered, so that what is
	 * advertised reads off the settings in one place. The SDK sends the builder's
	 * capabilities in {@code initialize}, so the two cannot disagree.
	 */
	private static AcpSchema.ClientCapabilities capabilities(AcpHarnessSettings settings) {
		return new AcpSchema.ClientCapabilities(
				new AcpSchema.FileSystemCapability(settings.filesystem().read(), settings.filesystem().write()),
				settings.terminal().enabled());
	}

	private static String version() {
		String implementation = AcpHarnessClientFactory.class.getPackage().getImplementationVersion();
		return implementation == null ? "0.1.0-SNAPSHOT" : implementation;
	}

	private static void closeQuietly(@Nullable AcpHarnessLogWatcher watcher) {
		if (watcher != null) {
			watcher.close();
		}
	}

	private static void closeQuietly(@Nullable SupervisedWebSocketTransport transport) {
		if (transport == null) {
			return;
		}
		try {
			// A transport that never connected has no socket to close; this releases the
			// client and executors it created in its constructor.
			transport.closeGracefully().block(Duration.ofSeconds(1));
		}
		catch (RuntimeException ex) {
			logger.debug("Closing an unconnected WebSocket transport did not complete cleanly", ex);
		}
	}

	private static void closeQuietly(AcpAsyncClient acp) {
		try {
			acp.closeGracefully().block(Duration.ofSeconds(5));
		}
		catch (RuntimeException ignored) {
			// Already failing; nothing useful to add.
		}
	}

}
