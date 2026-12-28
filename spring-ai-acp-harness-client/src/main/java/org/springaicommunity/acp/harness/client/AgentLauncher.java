package org.springaicommunity.acp.harness.client;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.AcpHarnessClientException;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.EnvironmentSettings;
import org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher;
import org.springaicommunity.acp.harness.process.AcpHarnessProcessSupervisor;
import org.springaicommunity.acp.harness.runtime.AcpHarnessLaunchSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.runtime.Executables;
import org.springaicommunity.acp.harness.transport.SupervisedWebSocketTransport;

import com.agentclientprotocol.sdk.client.transport.StdioAcpClientTransport;
import com.agentclientprotocol.sdk.spec.AcpClientTransport;

/**
 * Starts the agent an adapter describes, or finds the one already running, and says how
 * to reach it.
 */
final class AgentLauncher {

	private static final Logger logger = LoggerFactory.getLogger(AgentLauncher.class);

	private AgentLauncher() {
	}

	static LaunchedAgent launch(AcpHarnessRuntime runtime, AcpHarnessSettings settings) {
		AcpHarnessLaunchSpec launch = runtime.launch(settings);
		requireLaunchable(runtime, launch);
		return switch (launch) {
			case AcpHarnessLaunchSpec.Stdio stdio -> stdio(runtime, settings, stdio);
			case AcpHarnessLaunchSpec.WebSocket served -> served(runtime, settings, served);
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

	private static LaunchedAgent stdio(AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AcpHarnessLaunchSpec.Stdio stdio) {
		AgentDiagnostics diagnostics = new AgentDiagnostics();
		return new LaunchedAgent(stdioTransport(stdio, environment(runtime, settings), diagnostics), diagnostics,
				LaunchedAgent.Liveness.unknowable(), () -> {
				}, logWatcher(runtime, settings));
	}

	private static AcpClientTransport stdioTransport(AcpHarnessLaunchSpec.Stdio stdio, EnvironmentSettings environment,
			AgentDiagnostics diagnostics) {
		StdioAcpClientTransport transport = new StdioAcpClientTransport(stdio.toAgentParameters(environment));
		// An undrained stderr pipe eventually blocks the child process.
		transport.setStdErrorHandler(line -> {
			diagnostics.record(line);
			logger.debug("[agent] {}", line);
		});
		return transport;
	}

	/**
	 * Starts the agent's server if this library owns it, then describes a WebSocket to
	 * it.
	 *
	 * <p>
	 * The order is the point. A served agent that rejects its configuration exits about a
	 * second after it is spawned, so connecting first would produce "connection refused"
	 * for a problem the process already explained on its own output;
	 * {@link AcpHarnessProcessSupervisor} waits for readiness and reports what the agent
	 * said instead.
	 */
	private static LaunchedAgent served(AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AcpHarnessLaunchSpec.WebSocket served) {
		// Made first, since it connects to nothing yet and only needs closing.
		SupervisedWebSocketTransport transport = new SupervisedWebSocketTransport(served.uri(), served.headers());
		AtomicBoolean connected = new AtomicBoolean(true);
		transport.onDisconnect(() -> connected.set(false));
		AcpHarnessLaunchSpec.ManagedProcess process = served.process();
		if (process == null) {
			return new LaunchedAgent(transport, new AgentDiagnostics(),
					new LaunchedAgent.Liveness(true, connected::get), () -> closeQuietly(transport), null);
		}
		AcpHarnessProcessSupervisor supervisor = new AcpHarnessProcessSupervisor(runtime.id(), process,
				settings.pool().maxRestarts(), environment(runtime, settings));
		Runnable onClose = () -> {
			closeQuietly(transport);
			supervisor.close();
		};
		try {
			supervisor.start();
			// A restarted server is a new process behind the same address: this
			// connection is stale whatever the socket thinks, and the pool should replace
			// the client rather than reuse it.
			supervisor.addRestartListener(() -> connected.set(false));
			// Only a server this library started has an environment it knows, and
			// therefore a log it can find; an attached one is somebody else's process.
			return new LaunchedAgent(transport, new AgentDiagnostics(),
					new LaunchedAgent.Liveness(true, () -> connected.get() && supervisor.isHealthy()), onClose,
					logWatcher(runtime, settings));
		}
		catch (RuntimeException ex) {
			// Nothing else knows what was created here.
			onClose.run();
			throw ex;
		}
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
	 * How much of this JVM's environment the agent, and every command it runs here, may
	 * see: the application's setting, plus the variables the adapter says are the agent's
	 * own.
	 */
	static EnvironmentSettings environment(AcpHarnessRuntime runtime, AcpHarnessSettings settings) {
		return settings.environment().withPassThrough(runtime.environmentPassThrough());
	}

	private static void closeQuietly(SupervisedWebSocketTransport transport) {
		try {
			// A transport that never connected has no socket to close; this releases the
			// client and executors it created in its constructor.
			transport.closeGracefully().block(Duration.ofSeconds(1));
		}
		catch (RuntimeException ex) {
			logger.debug("Closing an unconnected WebSocket transport did not complete cleanly", ex);
		}
	}

}
