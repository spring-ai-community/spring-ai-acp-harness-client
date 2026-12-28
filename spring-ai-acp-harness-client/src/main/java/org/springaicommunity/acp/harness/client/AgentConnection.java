package org.springaicommunity.acp.harness.client;

import java.util.List;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.observation.AcpHarnessObservations;
import org.springaicommunity.acp.harness.permission.PendingPermissions;
import org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher;
import org.springaicommunity.acp.harness.runtime.AcpHarnessNotice;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.session.SessionLifecycle.McpFailures;
import org.springaicommunity.acp.harness.turn.SessionUpdateRouter;

import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * An agent that has been launched, initialized and signed in: what
 * {@link AcpHarnessClientFactory} hands to {@link DefaultAcpHarnessClient}.
 *
 * @param router receives the agent's updates; the client says where they go
 * @param permissions the requests the connection's handler is deciding, so a turn that
 * ends early can withdraw them
 * @param watcher the agent's own log, or null when there is none to read
 * @param alive whether the connection is still up, or null when it cannot tell
 * @param onClose run after the connection closes
 */
record AgentConnection(AcpAsyncClient acp, AcpHarnessRuntime runtime, AcpHarnessSettings settings,
		SessionUpdateRouter router, AcpSchema.InitializeResponse initialized, int protocolVersion,
		AcpHarnessObservations observations, PendingPermissions permissions, @Nullable AcpHarnessLogWatcher watcher,
		@Nullable BooleanSupplier alive, Runnable onClose) {

	List<AcpHarnessNotice> notices() {
		return watcher == null ? List.of() : watcher.notices();
	}

	McpFailures mcpFailures() {
		if (watcher == null) {
			return McpFailures.UNKNOWN;
		}
		return (server, timeout) -> {
			AcpHarnessNotice failure = watcher.awaitNotice(server, timeout);
			return failure == null ? null : failure.detail();
		};
	}

	boolean isAlive() {
		return alive == null || alive.getAsBoolean();
	}

}
