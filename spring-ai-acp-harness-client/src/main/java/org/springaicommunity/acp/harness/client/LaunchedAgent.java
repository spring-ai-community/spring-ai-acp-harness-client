package org.springaicommunity.acp.harness.client;

import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher;

import com.agentclientprotocol.sdk.client.transport.StdioAcpClientTransport;
import com.agentclientprotocol.sdk.spec.AcpClientTransport;

/**
 * An agent this client can reach, and what to release when it is done with it.
 *
 * @param diagnostics the agent's stderr, for a failed handshake to quote
 * @param onClose stops whatever was started to reach the agent, such as a supervised
 * server; safe to run twice
 * @param watcher the agent's own log, or null when there is none to watch
 */
record LaunchedAgent(AcpClientTransport transport, AgentDiagnostics diagnostics, Liveness liveness, Runnable onClose,
		@Nullable AcpHarnessLogWatcher watcher) {

	/** An agent somebody else started, which this client cannot see the health of. */
	static LaunchedAgent attached(AcpClientTransport transport, @Nullable AcpHarnessLogWatcher watcher) {
		return new LaunchedAgent(transport, new AgentDiagnostics(), Liveness.unknowable(), () -> {
		}, watcher);
	}

	void close() {
		if (watcher != null) {
			watcher.close();
		}
		onClose.run();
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
	record Liveness(boolean knowable, BooleanSupplier alive) {

		static Liveness unknowable() {
			return new Liveness(false, () -> true);
		}
	}

}
