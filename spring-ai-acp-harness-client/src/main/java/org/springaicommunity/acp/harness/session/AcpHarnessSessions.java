package org.springaicommunity.acp.harness.session;

import java.nio.file.Path;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;

/**
 * The conversations an agent has, as opposed to the turns run in them.
 *
 * <p>
 * Everything here is capability-gated, and that is the whole difficulty.
 * {@code session/new} and {@code session/prompt} are mandatory in ACP; listing, loading,
 * resuming, forking and deleting are not, and the three runtimes this library ships
 * adapters for do not agree on which of them exist. So the portable contract is not
 * "these operations work" but "these operations are askable, and {@link #supports}
 * answers before you spend a round trip finding out". An operation the agent did not
 * advertise throws {@link UnsupportedAcpHarnessOperationException} rather than failing on
 * the wire with an error code the caller would have to interpret.
 *
 * <p>
 * The distinction between {@link #load} and {@link #resume} is the protocol's, not this
 * library's: load replays the stored conversation as {@code session/update}
 * notifications, resume reattaches without replaying. Replay updates carry
 * {@code _meta.replay} and are dropped by {@code AcpHarnessEventMapper}, so neither one
 * leaks history into the next turn's event stream — but load pays for the replay on the
 * wire and resume does not.
 */
public interface AcpHarnessSessions {

	/** Every session the agent has stored, following pagination to the end. */
	List<StoredSession> list();

	/** Sessions stored against one working directory. */
	List<StoredSession> list(Path cwd);

	/**
	 * Binds {@code name} in this client to a session the agent already has, replaying its
	 * history.
	 *
	 * <p>
	 * The registry is the authority on names, so a name already in use is a programming
	 * error rather than a silent rebinding: a caller that meant to continue an open
	 * conversation should prompt it, and one that meant to replace it should
	 * {@link #close} it first.
	 */
	AcpHarnessSession load(String name, String sessionId);

	/** Binds {@code name} to an existing session without replaying its history. */
	AcpHarnessSession resume(String name, String sessionId);

	/**
	 * {@link #load(String, String)} on behalf of {@code principal}, whose MCP credentials
	 * the re-declared servers are called with. The two-argument form asks
	 * {@code McpSettings.principals()}.
	 */
	default AcpHarnessSession load(String name, String sessionId, @Nullable SessionPrincipal principal) {
		if (principal == null) {
			return load(name, sessionId);
		}
		throw new UnsupportedOperationException(getClass().getName() + " does not support session principals");
	}

	/** {@link #resume(String, String)} on behalf of {@code principal}. */
	default AcpHarnessSession resume(String name, String sessionId, @Nullable SessionPrincipal principal) {
		if (principal == null) {
			return resume(name, sessionId);
		}
		throw new UnsupportedOperationException(getClass().getName() + " does not support session principals");
	}

	/**
	 * Copies the open session {@code source} into a new one, opened here as {@code name}.
	 *
	 * <p>
	 * The fork starts with what the source had recorded when the agent copied it, and
	 * from then on the two are separate conversations: a prompt to one is never seen by
	 * the other. The source may be in the middle of a turn, which carries on undisturbed.
	 * What a fork taken then knows of the unfinished turn is the agent's to decide.
	 *
	 * <p>
	 * It shares the source's workspace, belongs to the same principal, and is configured
	 * as a new session of this client's would be, <em>not</em> restricted in any way: a
	 * fork that must only answer questions needs a mode or permission policy that says
	 * so.
	 *
	 * <p>
	 * A fork meant to be thrown away should be {@linkplain #delete deleted}, without
	 * being {@linkplain #close closed} first. Closing it leaves the copy stored on the
	 * agent.
	 * @throws IllegalStateException if {@code source} is not open, or {@code name} is
	 * @throws SessionOwnershipException if {@code source} belongs to someone else
	 */
	default AcpHarnessSession fork(String source, String name) {
		throw new UnsupportedOperationException(getClass().getName() + " does not support forking sessions");
	}

	/** {@link #fork(String, String)} by a caller acting for {@code principal}. */
	default AcpHarnessSession fork(String source, String name, @Nullable SessionPrincipal principal) {
		return fork(source, name, principal, AcpHarnessOptions.none());
	}

	/**
	 * Same, configured with {@code options} over this client's settings before it is
	 * returned, so what the agent applied can be read from
	 * {@link AcpHarnessSession#configuration()} <em>before</em> the fork's first prompt.
	 * A fork that depends on a mode to restrict it should check there: with
	 * {@code on-unsupported: warn}, a mode the agent refuses is only logged.
	 *
	 * <p>
	 * Pass the same options with each prompt to the fork. One without them asks for the
	 * client's own settings again.
	 */
	default AcpHarnessSession fork(String source, String name, @Nullable SessionPrincipal principal,
			AcpHarnessOptions options) {
		if (principal == null && options.equals(AcpHarnessOptions.none())) {
			return fork(source, name);
		}
		throw new UnsupportedOperationException(
				getClass().getName() + " does not support forking for a principal or with options");
	}

	/**
	 * Permanently removes a session from the agent, and forgets it here if it was open.
	 * It will not appear in {@link #list}.
	 */
	void delete(String sessionId);

	/**
	 * Ends the named session on the agent and forgets it here.
	 *
	 * <p>
	 * Always succeeds locally. {@code session/close} is attempted only when the agent
	 * advertised it, because an agent without it has no way to be told and the session
	 * simply ages out there.
	 */
	void close(String name);

	/** The named sessions this client currently holds open. */
	List<AcpHarnessSession> open();

	/** One of them, by name, or null when no session of that name is open. */
	@Nullable
	AcpHarnessSession find(String name);

	/**
	 * Whether the agent has {@code operation}: it advertised it, or its adapter knows it
	 * is there unadvertised.
	 */
	boolean supports(Operation operation);

	/** The optional session methods, and the ACP capability that gates each. */
	enum Operation {

		LIST("session/list"), LOAD("session/load"), RESUME("session/resume"), DELETE("session/delete"),
		CLOSE("session/close"), FORK("session/fork");

		private final String method;

		Operation(String method) {
			this.method = method;
		}

		/** The method's name within its group, which is also the capability's. */
		public String capability() {
			return method.substring(method.indexOf('/') + 1);
		}

		/**
		 * The ACP method name, used in the exception message so an operator can grep the
		 * spec.
		 */
		public String method() {
			return method;
		}

	}

}
