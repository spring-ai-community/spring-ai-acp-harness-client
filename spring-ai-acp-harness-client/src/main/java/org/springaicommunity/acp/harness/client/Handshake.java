package org.springaicommunity.acp.harness.client;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.AcpHarnessClientException;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.protocol.AcpProtocol;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;

import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.error.AcpVersionException;
import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * What {@code initialize} established: the agent's answer, and the version agreed.
 */
record Handshake(AcpSchema.InitializeResponse initialized, int protocolVersion) {

	private static final Logger logger = LoggerFactory.getLogger(Handshake.class);

	/**
	 * Initializes, agrees a protocol version and signs in: everything that happens once
	 * per connection before the first session.
	 */
	static Handshake perform(AcpAsyncClient acp, AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AgentDiagnostics diagnostics) {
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
			// not speak, and closes the connection. Worded as this library words its own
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
		// what to change. Reconciled rather than read, because goose 1.51 answers
		// whatever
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
			AcpSchema.InitializeResponse initialized, AgentDiagnostics diagnostics) {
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

}
