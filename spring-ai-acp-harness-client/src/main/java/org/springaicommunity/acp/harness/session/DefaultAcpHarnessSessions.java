package org.springaicommunity.acp.harness.session;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.client.AcpHarnessClientException;
import org.springaicommunity.acp.harness.config.AdvertisedSessionConfig;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.Validation;
import org.springaicommunity.acp.harness.mcp.McpAccess;

import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * {@link AcpHarnessSessions} over one connected agent.
 *
 * <p>
 * Pagination is followed to the end rather than exposed, because a cursor is a protocol
 * detail and an agent with more sessions than fit in one page is not a different kind of
 * agent; the walk is bounded so a misbehaving agent that always returns a cursor cannot
 * spin forever.
 */
public final class DefaultAcpHarnessSessions implements AcpHarnessSessions {

	private static final Logger logger = LoggerFactory.getLogger(DefaultAcpHarnessSessions.class);

	/**
	 * An agent that keeps handing back a cursor is broken; stop rather than paginate
	 * forever.
	 */
	private static final int MAX_PAGES = 100;

	private final com.agentclientprotocol.sdk.client.AcpAsyncClient acp;

	private final String runtimeId;

	private final AcpHarnessSettings settings;

	private final AcpSchema.@Nullable AgentCapabilities capabilities;

	private final SessionRegistry registry;

	/** Applies the negotiated tier to a session this class has just bound. */
	private final BiConsumer<AcpHarnessSession, AcpHarnessSettings> configure;

	/**
	 * Routes the re-declared MCP servers through the proxy, exactly as a new session's
	 * are.
	 */
	private final McpAccess mcpAccess;

	/**
	 * With an {@link McpAccess} of its own, which nothing closes: fine without a
	 * credentials provider, when it never starts a proxy, and meant for tests. A client
	 * passes the one it owns.
	 */
	public DefaultAcpHarnessSessions(com.agentclientprotocol.sdk.client.AcpAsyncClient acp, String runtimeId,
			AcpHarnessSettings settings, AcpSchema.@Nullable AgentCapabilities capabilities, SessionRegistry registry,
			Consumer<AcpHarnessSession> configure) {
		this(acp, runtimeId, settings, capabilities, registry, (session, effective) -> configure.accept(session),
				new McpAccess(settings.mcp().credentials(), settings.timeout()));
	}

	public DefaultAcpHarnessSessions(com.agentclientprotocol.sdk.client.AcpAsyncClient acp, String runtimeId,
			AcpHarnessSettings settings, AcpSchema.@Nullable AgentCapabilities capabilities, SessionRegistry registry,
			BiConsumer<AcpHarnessSession, AcpHarnessSettings> configure, McpAccess mcpAccess) {
		this.mcpAccess = mcpAccess;
		this.acp = acp;
		this.runtimeId = runtimeId;
		this.settings = settings;
		this.capabilities = capabilities;
		this.registry = registry;
		this.configure = configure;
	}

	@Override
	public List<StoredSession> list() {
		return list(settings.workspace());
	}

	@Override
	public List<StoredSession> list(Path cwd) {
		require(Operation.LIST);
		List<StoredSession> found = new ArrayList<>();
		String cursor = null;
		for (int page = 0; page < MAX_PAGES; page++) {
			AcpSchema.ListSessionsResponse response = acp
				.listSessions(new AcpSchema.ListSessionsRequest(cwd == null ? null : cwd.toString(), cursor, null))
				.block(settings.timeout());
			if (response == null) {
				break;
			}
			if (response.sessions() != null) {
				response.sessions()
					.stream()
					.filter(info -> info.sessionId() != null)
					.map(StoredSession::from)
					.forEach(found::add);
			}
			cursor = response.nextCursor();
			if (cursor == null || cursor.isBlank()) {
				return List.copyOf(found);
			}
		}
		logger.warn("Runtime '{}' kept returning a session/list cursor after {} pages; stopping with {} session(s)",
				runtimeId, MAX_PAGES, found.size());
		return List.copyOf(found);
	}

	@Override
	public AcpHarnessSession load(String name, String sessionId) {
		return load(name, sessionId, currentPrincipal());
	}

	@Override
	public AcpHarnessSession resume(String name, String sessionId) {
		return resume(name, sessionId, currentPrincipal());
	}

	@Override
	public AcpHarnessSession load(String name, String sessionId, @Nullable SessionPrincipal principal) {
		require(Operation.LOAD);
		return attach(name, sessionId, Operation.LOAD, principal);
	}

	@Override
	public AcpHarnessSession resume(String name, String sessionId, @Nullable SessionPrincipal principal) {
		require(Operation.RESUME);
		return attach(name, sessionId, Operation.RESUME, principal);
	}

	@Override
	public AcpHarnessSession fork(String source, String name) {
		return fork(source, name, currentPrincipal());
	}

	/**
	 * Unlike {@link #attach}, the registration cannot come first: the id is the agent's
	 * to issue. The name is checked before the call all the same, so the ordinary mistake
	 * costs no fork, and a fork that cannot be kept is deleted rather than closed, or its
	 * copy of the conversation would stay stored under an id nobody was told.
	 */
	@Override
	public AcpHarnessSession fork(String source, String name, @Nullable SessionPrincipal principal,
			AcpHarnessOptions options) {
		require(Operation.FORK);
		Validation.requireName(name, "session name");
		AcpHarnessSession original = registry.find(source);
		if (original == null) {
			throw new IllegalStateException("Session '" + source + "' is not open, so it cannot be forked");
		}
		if (!original.belongsTo(principal)) {
			throw new SessionOwnershipException(source);
		}
		if (registry.knows(name)) {
			throw new IllegalStateException("Session '" + name + "' is already open; choose another name for the fork");
		}
		McpAccess.Grant grant = mcpAccess.grant(principal, settings.mcpServers());
		AcpSchema.ForkSessionResponse response;
		try {
			response = sendFork(original.sessionId(), mcpServers(grant, "a fork"));
		}
		catch (RuntimeException ex) {
			grant.close();
			throw ex;
		}
		try {
			AcpHarnessSession fork = registry.adopt(name, response.sessionId(), principal, grant::close);
			fork.advertised(AdvertisedSessionConfig.of(response.configOptions(), response.modes()));
			// The copy starts in whatever mode the source's last turn asked for, and has
			// the same way back.
			fork.originals(original.originals());
			configure.accept(fork, settings.merge(options));
			logger.debug("Forked session '{}' into '{}' as {}", source, name, response.sessionId());
			return fork;
		}
		catch (RuntimeException ex) {
			discard(response.sessionId());
			throw ex;
		}
	}

	private AcpSchema.ForkSessionResponse sendFork(String sessionId, List<AcpSchema.McpServer> servers) {
		AcpSchema.ForkSessionResponse response = acp
			.forkSession(new AcpSchema.ForkSessionRequest(sessionId, settings.workspace().toString(), servers))
			.block(settings.timeout());
		if (response == null || response.sessionId() == null) {
			throw new AcpHarnessClientException(
					"Agent '" + runtimeId + "' did not answer session/fork for " + sessionId);
		}
		return response;
	}

	/** Removes a session nobody was given, by whichever method the agent has. */
	private void discard(String sessionId) {
		forget(sessionId);
		try {
			if (supports(Operation.DELETE)) {
				acp.deleteSession(new AcpSchema.DeleteSessionRequest(sessionId)).block(Duration.ofSeconds(5));
			}
			else if (supports(Operation.CLOSE)) {
				acp.closeSession(new AcpSchema.CloseSessionRequest(sessionId)).block(Duration.ofSeconds(5));
			}
		}
		catch (RuntimeException ex) {
			logger.debug("Could not remove session {} from the agent", sessionId, ex);
		}
	}

	private @Nullable SessionPrincipal currentPrincipal() {
		return settings.mcp().principals().current();
	}

	/**
	 * Binds an agent-side session to a local name.
	 *
	 * <p>
	 * The registration comes first and is undone if the call fails, so a failed load
	 * cannot leave a name pointing at a session this client never attached to. Once the
	 * agent has attached the session, undoing means closing it there too: a session the
	 * caller was told does not exist must not stay loaded on the agent, where it would
	 * count against its capacity until the process ends.
	 */
	private AcpHarnessSession attach(String name, String sessionId, Operation operation,
			@Nullable SessionPrincipal principal) {
		Validation.requireText(sessionId, "session id");
		McpAccess.Grant grant = mcpAccess.grant(principal, settings.mcpServers());
		AcpHarnessSession session = registry.adopt(name, sessionId, principal, grant::close);
		boolean attached = false;
		try {
			List<AcpSchema.McpServer> servers = mcpServers(grant, "re-attach");
			AdvertisedSessionConfig advertised = operation == Operation.LOAD ? sendLoad(sessionId, servers)
					: sendResume(sessionId, servers);
			attached = true;
			session.advertised(advertised);
			configure.accept(session, settings);
			logger.debug("Bound session '{}' to {} via {}", name, sessionId, operation.method());
			return session;
		}
		catch (RuntimeException ex) {
			if (attached) {
				close(name);
			}
			else {
				registry.remove(name);
			}
			throw ex;
		}
	}

	private AdvertisedSessionConfig sendLoad(String sessionId, List<AcpSchema.McpServer> servers) {
		AcpSchema.LoadSessionResponse response = acp
			.loadSession(new AcpSchema.LoadSessionRequest(sessionId, settings.workspace().toString(), servers))
			.block(settings.timeout());
		if (response == null) {
			throw new AcpHarnessClientException(
					"Agent '" + runtimeId + "' did not answer session/load for " + sessionId);
		}
		return AdvertisedSessionConfig.of(response.configOptions(), response.modes());
	}

	private AdvertisedSessionConfig sendResume(String sessionId, List<AcpSchema.McpServer> servers) {
		AcpSchema.ResumeSessionResponse response = acp
			.resumeSession(new AcpSchema.ResumeSessionRequest(sessionId, settings.workspace().toString(), servers))
			.block(settings.timeout());
		if (response == null) {
			throw new AcpHarnessClientException(
					"Agent '" + runtimeId + "' did not answer session/resume for " + sessionId);
		}
		return AdvertisedSessionConfig.of(response.configOptions(), response.modes());
	}

	/**
	 * The MCP servers to re-declare on this attach, named in the log on the way past.
	 *
	 * <p>
	 * {@code session/load}, {@code session/resume} and {@code session/fork} carry them
	 * exactly as {@code session/new} does, and fail to connect just as silently; see the
	 * note on {@code DefaultAcpHarnessClient}. Logged as configured, since a proxy URL
	 * would tell the reader nothing about what was asked for.
	 */
	private List<AcpSchema.McpServer> mcpServers(McpAccess.Grant grant, String occasion) {
		List<String> handed = McpAccess.describeHanded(settings.mcpServers(), grant);
		if (!handed.isEmpty() && logger.isInfoEnabled()) {
			logger.info("Handing {} MCP server(s) to the agent on {}: {}. The agent does not report "
					+ "back whether it connected to them.", handed.size(), occasion, handed);
		}
		return grant.servers().stream().map(m -> m.toAcp()).toList();
	}

	@Override
	public void delete(String sessionId) {
		require(Operation.DELETE);
		Validation.requireText(sessionId, "session id");
		// A deleted session that is still bound here would be a name pointing at nothing.
		forget(sessionId);
		acp.deleteSession(new AcpSchema.DeleteSessionRequest(sessionId)).block(settings.timeout());
	}

	private void forget(String sessionId) {
		registry.all()
			.stream()
			.filter(s -> sessionId.equals(s.sessionId()))
			.map(AcpHarnessSession::name)
			.forEach(registry::remove);
	}

	@Override
	public void close(String name) {
		AcpHarnessSession session = registry.remove(name);
		if (session == null) {
			return;
		}
		if (!supports(Operation.CLOSE)) {
			return;
		}
		try {
			acp.closeSession(new AcpSchema.CloseSessionRequest(session.sessionId())).block(Duration.ofSeconds(5));
		}
		catch (RuntimeException ex) {
			logger.debug("Could not close session {} on the agent", session.sessionId(), ex);
		}
	}

	@Override
	public List<AcpHarnessSession> open() {
		return registry.all();
	}

	@Override
	public @Nullable AcpHarnessSession find(String name) {
		return registry.find(name);
	}

	@Override
	public boolean supports(Operation operation) {
		if (capabilities == null) {
			return false;
		}
		if (operation == Operation.LOAD) {
			return Boolean.TRUE.equals(capabilities.loadSession());
		}
		AcpSchema.SessionCapabilities session = capabilities.sessionCapabilities();
		if (session == null) {
			return false;
		}
		// ACP signals these by presence: a non-null member means the method exists,
		// whatever it holds.
		return switch (operation) {
			case LIST -> session.list() != null;
			case RESUME -> session.resume() != null;
			case DELETE -> session.delete() != null;
			case CLOSE -> session.close() != null;
			case FORK -> session.fork() != null;
			case LOAD -> false;
		};
	}

	private void require(Operation operation) {
		if (!supports(operation)) {
			throw new UnsupportedAcpHarnessOperationException(runtimeId, operation);
		}
	}

}
