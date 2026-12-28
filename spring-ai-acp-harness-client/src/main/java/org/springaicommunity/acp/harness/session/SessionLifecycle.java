package org.springaicommunity.acp.harness.session;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.AcpHarnessClientException;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.AdvertisedSessionConfig;
import org.springaicommunity.acp.harness.config.McpServerSpec;
import org.springaicommunity.acp.harness.config.McpSettings;
import org.springaicommunity.acp.harness.config.Validation;
import org.springaicommunity.acp.harness.mcp.McpAccess;
import org.springaicommunity.acp.harness.protocol.SessionOperation;

import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Mono;

/**
 * How a session begins and ends on one connected agent. Internal: applications use
 * {@code AcpHarnessClient} and {@link AcpHarnessSessions}.
 *
 * <p>
 * There are four ways to get a session, {@code session/new}, {@code session/load},
 * {@code session/resume} and {@code session/fork}, and all go through the same steps:
 * grant the MCP servers to its principal, ask the agent, register the name, record what
 * the agent advertised, check its MCP servers, configure it. A step that fails undoes the
 * ones before it, here and on the agent, so a caller given an error is left with no
 * session.
 */
public final class SessionLifecycle {

	private static final Logger logger = LoggerFactory.getLogger(SessionLifecycle.class);

	private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

	private final AcpAsyncClient acp;

	private final String runtimeId;

	private final AcpHarnessSettings settings;

	private final AcpSchema.@Nullable AgentCapabilities capabilities;

	private final SessionRegistry registry;

	private final McpAccess mcpAccess;

	private final McpFailures mcpFailures;

	private final BiConsumer<DefaultAcpHarnessSession, AcpHarnessSettings> configurer;

	/**
	 * @param configurer applies the negotiated tier to a session, throwing when it cannot
	 */
	public SessionLifecycle(AcpAsyncClient acp, String runtimeId, AcpHarnessSettings settings,
			AcpSchema.@Nullable AgentCapabilities capabilities, SessionRegistry registry, McpAccess mcpAccess,
			McpFailures mcpFailures, BiConsumer<DefaultAcpHarnessSession, AcpHarnessSettings> configurer) {
		this.acp = acp;
		this.runtimeId = runtimeId;
		this.settings = settings;
		this.capabilities = capabilities;
		this.registry = registry;
		this.mcpAccess = mcpAccess;
		this.mcpFailures = mcpFailures;
		this.configurer = configurer;
	}

	/** Waits for the agent to report that an MCP server did not load. */
	@FunctionalInterface
	public interface McpFailures {

		/** For an agent whose log nobody reads: nothing is ever reported. */
		McpFailures UNKNOWN = (server, timeout) -> null;

		/**
		 * @return the agent's report, or null when none came in time
		 */
		@Nullable
		String await(String server, Duration timeout);

	}

	/** A session, and whether the call that asked for it is what created it. */
	public record Opened(DefaultAcpHarnessSession session, boolean created) {
	}

	// --- beginning

	/**
	 * Opens the named session, or returns the one already open under that name.
	 *
	 * <p>
	 * Only a session this call created is configured: the options of one already open
	 * belong to the turns that run in it, one of which may be running now. A turn that
	 * got to the new session first has the permit, and configures it itself.
	 */
	public DefaultAcpHarnessSession open(String name, @Nullable SessionPrincipal principal) {
		Opened opened = resolve(name, settings, principal);
		DefaultAcpHarnessSession session = opened.session();
		if (opened.created() && acquireTurn(session, Duration.ZERO)) {
			try {
				configure(opened, settings);
			}
			finally {
				session.endTurn();
			}
		}
		return session;
	}

	/**
	 * Same for a turn, without configuring anything: that changes a session another turn
	 * may be running in, so it waits until the caller holds the turn permit and calls
	 * {@link #configure}.
	 */
	public Opened resolve(String name, AcpHarnessSettings effective, @Nullable SessionPrincipal principal) {
		AtomicReference<@Nullable AdvertisedSessionConfig> advertised = new AtomicReference<>();
		DefaultAcpHarnessSession session = registry.resolve(name, principal, n -> {
			McpAccess.Grant grant = mcpAccess.grant(principal, effective.mcpServers());
			try {
				AcpSchema.NewSessionResponse response = awaitNewSession(n,
						acp.newSession(new AcpSchema.NewSessionRequest(effective.workspace().toString(),
								handOver(effective, grant, "session/new"))),
						effective.timeout());
				advertised.set(AdvertisedSessionConfig.of(response.configOptions(), response.modes()));
				return new SessionRegistry.Opened(response.sessionId(), grant::close);
			}
			catch (RuntimeException ex) {
				grant.close();
				throw ex;
			}
		});
		AdvertisedSessionConfig created = advertised.get();
		if (created == null) {
			return new Opened(session, false);
		}
		session.advertised(created);
		try {
			failIfAnMcpServerDidNotLoad(effective);
		}
		catch (RuntimeException ex) {
			close(name);
			throw ex;
		}
		return new Opened(session, true);
	}

	/**
	 * Configures a session whose turn permit the caller holds.
	 *
	 * <p>
	 * One this caller created and cannot configure is closed again: it has no
	 * conversation to keep yet, and a caller that gets an error has no reason to think it
	 * exists.
	 */
	public void configure(Opened opened, AcpHarnessSettings effective) {
		try {
			configurer.accept(opened.session(), effective);
		}
		catch (RuntimeException ex) {
			if (opened.created()) {
				close(opened.session().name());
			}
			throw ex;
		}
	}

	/** Waits for the session's turn permit; false when it did not come in time. */
	public static boolean acquireTurn(DefaultAcpHarnessSession session, Duration wait) {
		try {
			return session.tryBeginTurn(wait);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new AcpHarnessClientException("Interrupted waiting for session '" + session.name() + "'", ex);
		}
	}

	/**
	 * Binds an agent-side session to a local name with {@code session/load}, replaying
	 * its history.
	 */
	DefaultAcpHarnessSession load(String name, String sessionId, @Nullable SessionPrincipal principal) {
		return attach(name, sessionId, principal, SessionOperation.LOAD,
				servers -> acp
					.loadSession(new AcpSchema.LoadSessionRequest(sessionId, settings.workspace().toString(), servers))
					.map(response -> AdvertisedSessionConfig.of(response.configOptions(), response.modes())));
	}

	/** Same with {@code session/resume}, which replays nothing. */
	DefaultAcpHarnessSession resume(String name, String sessionId, @Nullable SessionPrincipal principal) {
		return attach(name, sessionId, principal, SessionOperation.RESUME,
				servers -> acp
					.resumeSession(
							new AcpSchema.ResumeSessionRequest(sessionId, settings.workspace().toString(), servers))
					.map(response -> AdvertisedSessionConfig.of(response.configOptions(), response.modes())));
	}

	private interface AttachCall {

		Mono<AdvertisedSessionConfig> send(List<AcpSchema.McpServer> servers);

	}

	/**
	 * The registration comes first and is undone if the call fails, so a failed load
	 * cannot leave a name pointing at a session this client never attached to. Once the
	 * agent has attached the session, undoing means closing it there too: a session the
	 * caller was told does not exist must not stay loaded on the agent, where it would
	 * count against its capacity until the process ends.
	 */
	private DefaultAcpHarnessSession attach(String name, String sessionId, @Nullable SessionPrincipal principal,
			SessionOperation operation, AttachCall call) {
		McpAccess.Grant grant = mcpAccess.grant(principal, settings.mcpServers());
		DefaultAcpHarnessSession session = registry.adopt(name, sessionId, principal, grant::close);
		AdvertisedSessionConfig advertised;
		try {
			advertised = call.send(handOver(settings, grant, operation.method())).block(settings.timeout());
			if (advertised == null) {
				throw notAnswered(operation, sessionId);
			}
		}
		catch (RuntimeException ex) {
			registry.remove(name);
			throw ex;
		}
		try {
			ready(session, advertised, settings);
		}
		catch (RuntimeException ex) {
			close(name);
			throw ex;
		}
		logger.debug("Bound session '{}' to {} via {}", name, sessionId, operation.method());
		return session;
	}

	/**
	 * Copies an open session into a new one.
	 *
	 * <p>
	 * Unlike {@link #attach}, the registration cannot come first: the id is the agent's
	 * to issue. The name is checked before the call all the same, so the ordinary mistake
	 * costs no fork, and a fork that cannot be kept is deleted rather than closed, or its
	 * copy of the conversation would stay stored under an id nobody was told.
	 * @param effective what to configure the fork with
	 */
	DefaultAcpHarnessSession fork(DefaultAcpHarnessSession source, String name, @Nullable SessionPrincipal principal,
			AcpHarnessSettings effective) {
		Validation.requireName(name, "session name");
		if (!source.belongsTo(principal)) {
			throw new SessionOwnershipException(source.name());
		}
		if (registry.knows(name)) {
			throw new IllegalStateException("Session '" + name + "' is already open; choose another name for the fork");
		}
		McpAccess.Grant grant = mcpAccess.grant(principal, settings.mcpServers());
		AcpSchema.ForkSessionResponse response;
		try {
			response = acp
				.forkSession(new AcpSchema.ForkSessionRequest(source.sessionId(), settings.workspace().toString(),
						handOver(settings, grant, SessionOperation.FORK.method())))
				.block(settings.timeout());
			if (response == null || response.sessionId() == null) {
				throw notAnswered(SessionOperation.FORK, source.sessionId());
			}
		}
		catch (RuntimeException ex) {
			grant.close();
			throw ex;
		}
		try {
			DefaultAcpHarnessSession fork = registry.adopt(name, response.sessionId(), principal, grant::close);
			// The copy starts in whatever mode the source's last turn asked for, and has
			// the same way back.
			fork.originals(source.originals());
			ready(fork, AdvertisedSessionConfig.of(response.configOptions(), response.modes()), effective);
			logger.debug("Forked session '{}' into '{}' as {}", source.name(), name, response.sessionId());
			return fork;
		}
		catch (RuntimeException ex) {
			discard(response.sessionId());
			throw ex;
		}
	}

	/** The steps after the agent has answered, for a session nobody else can see yet. */
	private void ready(DefaultAcpHarnessSession session, AdvertisedSessionConfig advertised,
			AcpHarnessSettings effective) {
		session.advertised(advertised);
		failIfAnMcpServerDidNotLoad(effective);
		configurer.accept(session, effective);
	}

	private AcpHarnessClientException notAnswered(SessionOperation operation, String sessionId) {
		return new AcpHarnessClientException(
				"Agent '" + runtimeId + "' did not answer " + operation.method() + " for " + sessionId);
	}

	/**
	 * Waits for {@code session/new}, and if the caller stops waiting first, closes the
	 * session the agent may still be creating: the request is already on the wire, and an
	 * answer that arrives after the caller has gone would name a session nothing could
	 * close.
	 *
	 * <p>
	 * That covers an interrupt, which is what a cancelled turn on {@code boundedElastic}
	 * delivers. It cannot cover the timeout: the SDK bounds every request by the same
	 * {@code timeout} and drops an answer that comes after it, so a session the agent
	 * creates that late stays on the agent.
	 */
	private AcpSchema.NewSessionResponse awaitNewSession(String name, Mono<AcpSchema.NewSessionResponse> request,
			Duration timeout) {
		// Reactor's future completes with null for an empty Mono; the SDK's never is.
		CompletableFuture<AcpSchema.@Nullable NewSessionResponse> answer = request.toFuture();
		try {
			AcpSchema.NewSessionResponse response = answer.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
			if (response == null || response.sessionId() == null) {
				throw new AcpHarnessClientException("Agent did not return a session id for '" + name + "'");
			}
			return response;
		}
		catch (TimeoutException ex) {
			closeWhenAnswered(name, answer);
			throw notCreated(name, timeout);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			closeWhenAnswered(name, answer);
			throw new AcpHarnessClientException("Interrupted waiting for session/new for '" + name + "'", ex);
		}
		catch (ExecutionException ex) {
			if (ex.getCause() instanceof TimeoutException) {
				throw notCreated(name, timeout);
			}
			if (ex.getCause() instanceof RuntimeException failure) {
				throw failure;
			}
			throw new AcpHarnessClientException("session/new failed for '" + name + "'", ex.getCause());
		}
	}

	private static AcpHarnessClientException notCreated(String name, Duration timeout) {
		return new AcpHarnessClientException("Agent did not answer session/new for '" + name + "' within " + timeout);
	}

	/** Runs on the thread delivering the late answer, so it must not wait. */
	private void closeWhenAnswered(String name, CompletableFuture<AcpSchema.@Nullable NewSessionResponse> answer) {
		answer.thenAccept(late -> {
			if (late != null && late.sessionId() != null) {
				logger.warn("Agent answered session/new for '{}' after the caller gave up; closing session {}", name,
						late.sessionId());
				closeRemoteWithoutWaiting(late.sessionId());
			}
		});
	}

	/**
	 * The MCP servers to declare to the agent, named in the log on the way past.
	 *
	 * <p>
	 * At INFO on purpose, and not something the library can do better. An agent that
	 * fails to connect to an MCP server reports nothing over ACP — {@code session/new}
	 * succeeds, no {@code session/update} is sent, and on goose 1.51 not even a line on
	 * stderr — so the application gets a working session whose model silently has no
	 * tools, and the only symptom is the model saying so in prose. This cannot detect
	 * that. It does put what was requested in the log beside it, which is most of the
	 * distance to the diagnosis. Logged as configured, since a proxy URL would tell the
	 * reader nothing about what was asked for. See
	 * {@code docs/configuration/mcp-servers.md}.
	 */
	private static List<AcpSchema.McpServer> handOver(AcpHarnessSettings effective, McpAccess.Grant grant,
			String method) {
		List<String> handed = McpAccess.describeHanded(effective.mcpServers(), grant);
		if (!handed.isEmpty()) {
			logger.info("Handing {} MCP server(s) to the agent on {}: {}. The agent does not report back "
					+ "whether it connected to them.", handed.size(), method, handed);
		}
		return grant.servers().stream().map(server -> server.toAcp()).toList();
	}

	/**
	 * Refuses a session whose MCP servers the agent says it could not load.
	 *
	 * <p>
	 * Off unless the application asks for it, and it can only ever act on a report the
	 * agent actually made — silence opens the session, because silence is the normal case
	 * and the whole point of the feature is that this library never infers an MCP failure
	 * it was not told about.
	 *
	 * <p>
	 * The wait is what makes it reliable rather than a coin toss: the agent writes the
	 * line and answers {@code session/new} within the same tenth of a second, in no
	 * guaranteed order. Only when the servers are handed over, never on a later turn: a
	 * named session is resolved again on every prompt, and waiting out the detection
	 * window each time would charge every turn for a report that cannot come any more.
	 */
	private void failIfAnMcpServerDidNotLoad(AcpHarnessSettings effective) {
		if (mcpFailures == McpFailures.UNKNOWN
				|| effective.mcp().onServerFailure() != McpSettings.OnServerFailure.FAIL) {
			return;
		}
		for (McpServerSpec server : effective.mcpServers()) {
			String failure = mcpFailures.await(server.name(), effective.mcp().detectTimeout());
			if (failure != null) {
				throw new AcpHarnessClientException("Agent '" + runtimeId + "' could not load MCP server '"
						+ server.name() + "', so this session would have run without its tools; the agent reported: "
						+ failure);
			}
		}
	}

	// --- ending

	/**
	 * Forgets a session and closes it on the agent, waiting for the acknowledgement.
	 *
	 * <p>
	 * Only safe from a thread that is not the one delivering the agent's replies, which
	 * in practice means the caller's own or the pool's sweeper. See
	 * {@link #closeWithoutWaiting} for why the distinction is not a stylistic one.
	 */
	public void close(String name) {
		DefaultAcpHarnessSession session = registry.remove(name);
		if (session != null) {
			closeRemote(session.sessionId());
		}
	}

	/**
	 * Same without waiting, for the end of a throwaway turn.
	 *
	 * <p>
	 * The waiting version cannot be used there, and the reason is worth writing down. A
	 * turn's teardown runs on whichever thread delivered the turn's last event, and for a
	 * stdio agent that is the transport's own inbound thread — the thread that would have
	 * to deliver the reply this call is waiting for. Blocking it deadlocks, and the
	 * deadlock is invisible because the five-second timeout resolves it: every ephemeral
	 * turn simply took five seconds longer than it should have, and the session was left
	 * open on the agent anyway. Nothing failed, so nothing said so.
	 */
	public void closeWithoutWaiting(String name) {
		DefaultAcpHarnessSession session = registry.remove(name);
		if (session != null) {
			closeRemoteWithoutWaiting(session.sessionId());
		}
	}

	/** Closes the sessions nobody has used for {@code ttl} and that are not mid-turn. */
	public void closeIdle(Duration ttl) {
		registry.evictIdle(ttl).forEach(session -> closeRemote(session.sessionId()));
	}

	/** Closes every session, for a client that is closing. */
	public void closeAll() {
		registry.all().forEach(session -> closeRemote(session.sessionId()));
		registry.clear();
	}

	/** Deletes a session from the agent, and forgets any name it is open under. */
	void delete(String sessionId) {
		// A deleted session that is still bound here would be a name pointing at nothing.
		forget(sessionId);
		acp.deleteSession(new AcpSchema.DeleteSessionRequest(sessionId)).block(settings.timeout());
	}

	/** Removes a session nobody was given, by whichever method the agent has. */
	private void discard(String sessionId) {
		forget(sessionId);
		if (!supports(SessionOperation.DELETE)) {
			closeRemote(sessionId);
			return;
		}
		try {
			acp.deleteSession(new AcpSchema.DeleteSessionRequest(sessionId)).block(CLOSE_TIMEOUT);
		}
		catch (RuntimeException ex) {
			logger.debug("Could not remove session {} from the agent", sessionId, ex);
		}
	}

	private void forget(String sessionId) {
		DefaultAcpHarnessSession bound = registry.findBySessionId(sessionId);
		if (bound != null) {
			registry.remove(bound.name());
		}
	}

	private void closeRemote(String sessionId) {
		if (!supports(SessionOperation.CLOSE)) {
			return;
		}
		try {
			acp.closeSession(new AcpSchema.CloseSessionRequest(sessionId)).block(CLOSE_TIMEOUT);
		}
		catch (RuntimeException ex) {
			// The agent may already have dropped the session.
			logger.debug("Could not close session {} on the agent", sessionId, ex);
		}
	}

	private void closeRemoteWithoutWaiting(String sessionId) {
		if (!supports(SessionOperation.CLOSE)) {
			return;
		}
		acp.closeSession(new AcpSchema.CloseSessionRequest(sessionId)).subscribe(ignored -> {
		}, ex -> logger.debug("Could not close session {} on the agent", sessionId, ex));
	}

	/** Whether the agent advertised {@code operation}. */
	boolean supports(SessionOperation operation) {
		if (capabilities == null) {
			return false;
		}
		if (operation == SessionOperation.LOAD) {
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

}
