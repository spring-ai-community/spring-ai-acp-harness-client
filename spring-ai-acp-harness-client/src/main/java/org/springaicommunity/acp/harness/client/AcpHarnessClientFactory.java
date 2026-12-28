package org.springaicommunity.acp.harness.client;

import java.time.Duration;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.observation.AcpHarnessObservations;
import org.springaicommunity.acp.harness.permission.AnnouncedToolCalls;
import org.springaicommunity.acp.harness.permission.PendingPermissions;
import org.springaicommunity.acp.harness.permission.PermissionPolicy;
import org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.skill.SkillInstaller;
import org.springaicommunity.acp.harness.transport.UnadvertisedOperationsTransport;
import org.springaicommunity.acp.harness.turn.SessionUpdateRouter;
import org.springaicommunity.acp.harness.workspace.WorkspaceFileSystem;
import org.springaicommunity.acp.harness.workspace.WorkspaceTerminals;

import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.client.AcpClient;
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
 * agent calls the options a client may set. {@link AgentLauncher} starts the agent and
 * {@link Handshake} introduces this client to it. Skills need no adapter: every runtime
 * reads them from the workspace, so they are installed here.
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
		// rather than in an adapter, because every runtime reads them from the same
		// place.
		SkillInstaller.installOnce(settings);
		runtime.provision(settings);

		LaunchedAgent launched = AgentLauncher.launch(runtime, settings);
		try {
			return connect(runtime, settings, launched, observations);
		}
		catch (RuntimeException ex) {
			// A failed construction must not leave a supervisor, a transport or a log
			// watcher behind for a client that was never handed out.
			launched.close();
			throw ex;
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
		return connect(runtime, settings, LaunchedAgent.attached(launched, watcher), observations);
	}

	private static AcpHarnessClient connect(AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			LaunchedAgent launched, AcpHarnessObservations observations) {
		SessionUpdateRouter router = new SessionUpdateRouter();
		PendingPermissions permissions = new PendingPermissions();
		AnnouncedToolCalls announced = new AnnouncedToolCalls();

		WorkspaceFileSystem files = new WorkspaceFileSystem(settings.workspace(), settings.filesystem());
		WorkspaceTerminals terminals = new WorkspaceTerminals(files.jail(), settings.terminal(),
				AgentLauncher.environment(runtime, settings));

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
			handshake = Handshake.perform(acp, runtime, settings, launched.diagnostics());
		}
		catch (RuntimeException ex) {
			closeQuietly(acp);
			release.run();
			throw ex;
		}

		LaunchedAgent.Liveness liveness = launched.liveness();
		return new DefaultAcpHarnessClient(new AgentConnection(acp, runtime, settings, router, handshake.initialized(),
				handshake.protocolVersion(), observations, permissions, launched.watcher(),
				liveness.knowable() ? liveness.alive() : null, release));
	}

	private static AcpClientTransport completed(AcpClientTransport transport, AcpHarnessRuntime runtime) {
		return runtime.unadvertisedOperations().isEmpty() ? transport
				: new UnadvertisedOperationsTransport(transport, runtime.unadvertisedOperations());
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

	private static void closeQuietly(AcpAsyncClient acp) {
		try {
			acp.closeGracefully().block(Duration.ofSeconds(5));
		}
		catch (RuntimeException ignored) {
			// Already failing; nothing useful to add.
		}
	}

}
