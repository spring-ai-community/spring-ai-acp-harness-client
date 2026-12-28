package org.springaicommunity.acp.harness.client;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.AcpHarnessClientException;
import org.springaicommunity.acp.harness.client.SessionPlacement.Lease;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.mcp.McpScope;
import org.springaicommunity.acp.harness.observation.AcpHarnessObservations;
import org.springaicommunity.acp.harness.protocol.AcpProtocol;
import org.springaicommunity.acp.harness.protocol.SessionOperation;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.session.AcpHarnessSession;
import org.springaicommunity.acp.harness.session.AcpHarnessSessions;
import org.springaicommunity.acp.harness.session.SessionPrincipal;
import org.springaicommunity.acp.harness.session.SessionPrincipalResolver;
import org.springaicommunity.acp.harness.session.StoredSession;

import reactor.core.publisher.Flux;

/**
 * Several agent connections behind one {@link AcpHarnessClient}.
 *
 * <p>
 * An agent runs one turn at a time per session, and the thing it spends that turn doing
 * is waiting on a model. So the reason to run more than one process is unrelated
 * conversations that want to make progress at once; the reason a pool exists even when
 * there is exactly one is the other two jobs it does — replacing a connection whose agent
 * has died, and closing sessions nobody has touched for an hour.
 *
 * <p>
 * <strong>A named session is sticky.</strong> Conversation state lives inside the agent
 * process, so a name assigned to one connection must keep going back to it; a pool that
 * balanced every turn independently would hand the second turn of a conversation to a
 * process that had never heard of it. Assignment happens once, to whichever connection is
 * holding the fewest sessions, and only a session that is closed or evicted gives its
 * place up.
 *
 * <p>
 * Connections are built lazily, so a pool of four does not start four agents at once for
 * an application that only ever has one conversation. A connection that reports itself
 * dead is closed and rebuilt on next use, up to the restart budget — and note the honest
 * limit here: a stdio agent cannot report anything, so for that transport this recovers
 * from a connection that never opened rather than one that died. See
 * {@link AcpHarnessClient#isAlive()}.
 *
 * <p>
 * <strong>A runtime that shares MCP servers across its sessions gets one principal per
 * process.</strong> Such an agent ({@link McpScope#PROCESS}) sends every session's MCP
 * calls through the route declared last, so two users on one process would act as each
 * other. Under that scope a session goes to a process already serving its principal, or
 * to one serving nobody; a process that last served someone else is restarted before it
 * is handed over, so nothing it held carries across. {@code max-processes} is then the
 * number of users who can hold sessions at once.
 */
public final class AcpHarnessClientPool implements AcpHarnessClient {

	/**
	 * Sweeping four times per TTL means an evicted session is at most a quarter-TTL late.
	 */
	private static final int SWEEPS_PER_TTL = 4;

	private static final Duration MAX_SWEEP_INTERVAL = Duration.ofMinutes(5);

	private final String runtimeId;

	/**
	 * Asked eagerly, on the caller's thread, since connections are chosen later on
	 * subscription.
	 */
	private final SessionPrincipalResolver principals;

	private final SessionPlacement placement;

	private final ScheduledExecutorService sweeper;

	private final AtomicBoolean closed = new AtomicBoolean();

	/**
	 * A pool over the given runtime, connecting through {@link AcpHarnessClientFactory}.
	 */
	public AcpHarnessClientPool(AcpHarnessRuntime runtime, AcpHarnessSettings settings) {
		this(runtime, settings, AcpHarnessObservations.NONE);
	}

	/** Same, with every turn on every connection reported to {@code observations}. */
	public AcpHarnessClientPool(AcpHarnessRuntime runtime, AcpHarnessSettings settings,
			AcpHarnessObservations observations) {
		this(runtime.id(), settings, () -> AcpHarnessClientFactory.create(runtime, settings, observations),
				runtime.mcpScope());
	}

	/**
	 * A pool over an arbitrary supplier of connections.
	 * @param connect called once per connection, and again when one is replaced
	 */
	public AcpHarnessClientPool(String runtimeId, AcpHarnessSettings settings, Supplier<AcpHarnessClient> connect) {
		this(runtimeId, settings, connect, McpScope.SESSION);
	}

	/**
	 * Same, for a runtime whose MCP scope is given.
	 * @param mcpScope where the runtime keeps a session's MCP servers; see
	 * {@link AcpHarnessRuntime#mcpScope()}
	 */
	public AcpHarnessClientPool(String runtimeId, AcpHarnessSettings settings, Supplier<AcpHarnessClient> connect,
			@Nullable McpScope mcpScope) {
		this.runtimeId = runtimeId;
		this.principals = settings.mcp().principals();
		this.placement = new SessionPlacement(runtimeId, settings.pool(),
				mcpScope == null ? McpScope.SESSION : mcpScope, connect, this::requireOpen);
		this.sweeper = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "acp-pool-" + runtimeId);
			thread.setDaemon(true);
			return thread;
		});
		long interval = Math.min(settings.sessionTtl().toMillis() / SWEEPS_PER_TTL, MAX_SWEEP_INTERVAL.toMillis());
		this.sweeper.scheduleWithFixedDelay(placement::sweep, interval, Math.max(interval, 1000L),
				TimeUnit.MILLISECONDS);
	}

	@Override
	public String runtimeId() {
		return runtimeId;
	}

	/**
	 * What the agent said about itself, if this pool has spoken to one.
	 *
	 * <p>
	 * Null rather than connecting: an agent's identity comes from the handshake, so
	 * answering would mean starting a process, and the caller most likely to ask is a
	 * health endpoint.
	 */
	@Override
	public @Nullable AcpHarnessInfo harnessInfo() {
		return placement.connected()
			.map(AcpHarnessClient::harnessInfo)
			.filter(Objects::nonNull)
			.findFirst()
			.orElse(null);
	}

	@Override
	public boolean isAlive() {
		return !closed.get() && placement.usable();
	}

	/**
	 * The version an open connection negotiated, or v1 when none is open.
	 *
	 * <p>
	 * Like {@link #harnessInfo()}, this will not start an agent to find out: every
	 * connection in a pool runs the same runtime with the same settings, so the first one
	 * to have spoken is the answer for all of them.
	 */
	@Override
	public int protocolVersion() {
		return placement.connected().findFirst().map(AcpHarnessClient::protocolVersion).orElse(AcpProtocol.V1);
	}

	@Override
	public PromptSpec prompt() {
		return new PromptRequest.Builder(new PooledTurns(), this::currentPrincipal);
	}

	@Override
	public AcpHarnessSession openSession(String name) {
		return openSession(name, currentPrincipal());
	}

	@Override
	public AcpHarnessSession openSession(String name, @Nullable SessionPrincipal principal) {
		return clientFor(name, principal).openSession(name, principal);
	}

	private @Nullable SessionPrincipal currentPrincipal() {
		return principals.current();
	}

	@Override
	public @Nullable AcpHarnessSession session(String name) {
		AcpHarnessClient client = placement.find(name);
		return client == null ? null : client.session(name);
	}

	@Override
	public AcpHarnessSessions sessions() {
		return new PooledSessions();
	}

	@Override
	public Flux<AcpHarnessEvent> unprompted(String name) {
		return unprompted(name, currentPrincipal());
	}

	/**
	 * The session's out-of-turn events, from the process it is open in. The Flux
	 * completes if that process is restarted, since the session goes with it.
	 */
	@Override
	public Flux<AcpHarnessEvent> unprompted(String name, @Nullable SessionPrincipal principal) {
		AcpHarnessClient client = placement.find(name);
		if (client == null) {
			throw new IllegalStateException(
					"No session named '" + name + "' is open; open it, or run a turn in it, before listening to it");
		}
		return client.unprompted(name, principal);
	}

	@Override
	public void evictIdleSessions() {
		placement.sweep();
	}

	@Override
	public void close() {
		if (!closed.compareAndSet(false, true)) {
			return;
		}
		sweeper.shutdownNow();
		placement.close();
	}

	/** How many connections are currently open. Exposed for tests and diagnostics. */
	public int openConnections() {
		return (int) placement.connected().count();
	}

	private AcpHarnessClient clientFor(String name, @Nullable SessionPrincipal principal) {
		requireOpen();
		return placement.named(name, principal);
	}

	private AcpHarnessClient any() {
		requireOpen();
		return placement.any();
	}

	/**
	 * Checked before any pool state is touched, and again by
	 * {@link PooledConnection#client()} for a close that arrives after this.
	 */
	private void requireOpen() {
		if (closed.get()) {
			throw new AcpHarnessClientException("The pool for runtime '" + runtimeId + "' is closed");
		}
	}

	/** Runs each prompt on the connection its session belongs to. */
	private final class PooledTurns implements PromptRequest.Runner {

		@Override
		public AcpHarnessResponse call(PromptRequest request) {
			Lease lease = lease(request);
			try {
				return request.on(lease.client()).call();
			}
			finally {
				lease.release().run();
			}
		}

		/**
		 * Deferred so that choosing the connection, like everything else about the turn,
		 * happens on subscription rather than when the stream was described.
		 */
		@Override
		public AcpHarnessStream stream(PromptRequest request) {
			return () -> Flux.defer(() -> {
				Lease lease = lease(request);
				try {
					return request.on(lease.client()).stream().events().doFinally(signal -> lease.release().run());
				}
				catch (RuntimeException ex) {
					lease.release().run();
					throw ex;
				}
			});
		}

		private Lease lease(PromptRequest request) {
			requireOpen();
			String name = request.sessionName();
			return name == null ? placement.unnamed(request.principal())
					: new Lease(placement.named(name, request.principal()), () -> {
					});
		}

	}

	/** Session operations across every connection in the pool. */
	private final class PooledSessions implements AcpHarnessSessions {

		@Override
		public List<StoredSession> list() {
			return any().sessions().list();
		}

		@Override
		public List<StoredSession> list(Path cwd) {
			return any().sessions().list(cwd);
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
			return clientFor(name, principal).sessions().load(name, sessionId, principal);
		}

		@Override
		public AcpHarnessSession resume(String name, String sessionId, @Nullable SessionPrincipal principal) {
			return clientFor(name, principal).sessions().resume(name, sessionId, principal);
		}

		@Override
		public AcpHarnessSession fork(String source, String name) {
			return fork(source, name, currentPrincipal());
		}

		/**
		 * In the process that has the source open: see {@link SessionPlacement#beside}.
		 */
		@Override
		public AcpHarnessSession fork(String source, String name, @Nullable SessionPrincipal principal,
				AcpHarnessOptions options) {
			requireOpen();
			AcpHarnessClient client = placement.beside(source, name);
			try {
				return client.sessions().fork(source, name, principal, options);
			}
			catch (RuntimeException ex) {
				placement.release(name);
				throw ex;
			}
		}

		/**
		 * On the connection that has the session open, if one does: an agent told by
		 * another process would drop the stored copy and keep the live one.
		 */
		@Override
		public void delete(String sessionId) {
			AcpHarnessSession held = open().stream()
				.filter(session -> session.sessionId().equals(sessionId))
				.findFirst()
				.orElse(null);
			AcpHarnessClient client = held == null ? null : placement.find(held.name());
			if (held == null || client == null) {
				any().sessions().delete(sessionId);
				return;
			}
			client.sessions().delete(sessionId);
			placement.release(held.name());
		}

		@Override
		public void close(String name) {
			AcpHarnessClient client = placement.release(name);
			if (client != null) {
				client.sessions().close(name);
			}
		}

		@Override
		public List<AcpHarnessSession> open() {
			return placement.connected().flatMap(client -> client.sessions().open().stream()).toList();
		}

		@Override
		public @Nullable AcpHarnessSession find(String name) {
			return session(name);
		}

		@Override
		public boolean supports(SessionOperation operation) {
			return any().sessions().supports(operation);
		}

	}

}
