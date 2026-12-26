package org.springaicommunity.acp.harness.client;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.PoolSettings;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.observation.AcpHarnessObservations;
import org.springaicommunity.acp.harness.protocol.AcpProtocol;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime.McpScope;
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

	private static final Logger logger = LoggerFactory.getLogger(AcpHarnessClientPool.class);

	/**
	 * Sweeping four times per TTL means an evicted session is at most a quarter-TTL late.
	 */
	private static final int SWEEPS_PER_TTL = 4;

	private static final Duration MAX_SWEEP_INTERVAL = Duration.ofMinutes(5);

	private final String runtimeId;

	private final PoolSettings pool;

	private final Supplier<AcpHarnessClient> connect;

	/**
	 * Asked eagerly, on the caller's thread, since connections are chosen later on
	 * subscription.
	 */
	private final SessionPrincipalResolver principals;

	private final McpScope mcpScope;

	/**
	 * Held while a session is placed under {@link McpScope#PROCESS}, so two principals
	 * cannot both claim the same idle process.
	 */
	private final Object placement = new Object();

	private final List<Slot> slots;

	/** Which connection owns a given session name. The stickiness rule, made concrete. */
	private final Map<String, Slot> assignment = new ConcurrentHashMap<>();

	/**
	 * Names whose session was already missing at the previous sweep. See
	 * {@link #sweep()}.
	 */
	private final Set<String> missedLastSweep = ConcurrentHashMap.newKeySet();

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
		this.mcpScope = mcpScope == null ? McpScope.SESSION : mcpScope;
		this.pool = settings.pool();
		this.connect = connect;
		this.principals = settings.mcp().principals();
		this.slots = new ArrayList<>(pool.maxProcesses());
		for (int i = 0; i < pool.maxProcesses(); i++) {
			slots.add(new Slot(i));
		}
		this.sweeper = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "acp-pool-" + runtimeId);
			thread.setDaemon(true);
			return thread;
		});
		long interval = Math.min(settings.sessionTtl().toMillis() / SWEEPS_PER_TTL, MAX_SWEEP_INTERVAL.toMillis());
		this.sweeper.scheduleWithFixedDelay(this::sweep, interval, Math.max(interval, 1000L), TimeUnit.MILLISECONDS);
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
		return connected().map(AcpHarnessClient::harnessInfo).filter(Objects::nonNull).findFirst().orElse(null);
	}

	@Override
	public boolean isAlive() {
		return !closed.get() && slots.stream().anyMatch(slot -> !slot.exhausted());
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
		return connected().findFirst().map(AcpHarnessClient::protocolVersion).orElse(AcpProtocol.V1);
	}

	@Override
	public PromptSpec prompt() {
		return new PooledPromptSpec();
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
		Slot slot = assignment.get(name);
		AcpHarnessClient client = slot == null ? null : slot.connected();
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
		Slot slot = assignment.get(name);
		AcpHarnessClient client = slot == null ? null : slot.connected();
		if (client == null) {
			throw new IllegalStateException(
					"No session named '" + name + "' is open; open it, or run a turn in it, before listening to it");
		}
		return client.unprompted(name, principal);
	}

	@Override
	public void evictIdleSessions() {
		sweep();
	}

	@Override
	public void close() {
		if (!closed.compareAndSet(false, true)) {
			return;
		}
		sweeper.shutdownNow();
		assignment.clear();
		slots.forEach(Slot::discard);
	}

	/** How many connections are currently open. Exposed for tests and diagnostics. */
	public int openConnections() {
		return (int) connected().count();
	}

	/**
	 * Closes idle sessions and forgets the names that held them.
	 *
	 * <p>
	 * A name is only forgotten after it has been missing across <em>two</em> sweeps, and
	 * that is not caution for its own sake. Assigning a name and opening its session are
	 * two steps, and a sweep landing between them would see a name whose session does not
	 * exist yet, forget the assignment, and send the very next call to whichever
	 * connection is now least loaded — the duplicate-conversation failure again, arriving
	 * only under timing. Two sweeps are minutes apart, which no session-open is.
	 *
	 * <p>
	 * Forgetting at all is about the map's size rather than the pool's capacity: load is
	 * counted from the sessions a connection actually holds, so a stale entry costs one
	 * map entry and nothing else.
	 */
	private void sweep() {
		try {
			connected().forEach(AcpHarnessClient::evictIdleSessions);
			assignment.entrySet().removeIf(entry -> gone(entry) && !missedLastSweep.add(entry.getKey()));
			missedLastSweep.retainAll(assignment.keySet());
		}
		catch (RuntimeException ex) {
			logger.debug("Idle session sweep failed", ex);
		}
	}

	/** Whether the connection that owns this name no longer has its session. */
	private static boolean gone(Map.Entry<String, Slot> entry) {
		AcpHarnessClient client = entry.getValue().connected();
		return client == null || client.session(entry.getKey()) == null;
	}

	/**
	 * The connection that owns {@code name}, assigning one if this is the first time.
	 *
	 * <p>
	 * The re-assertion afterwards is not belt and braces. Replacing a dead connection
	 * releases every name that was assigned to it, including this one, and without
	 * putting it back the very next call would assign the name afresh — to whichever
	 * connection is now least loaded, which is precisely <em>not</em> the one that just
	 * opened the session. The conversation would then exist twice, on two processes,
	 * under one name.
	 */
	private AcpHarnessClient clientFor(String name, @Nullable SessionPrincipal principal) {
		requireOpen();
		if (mcpScope == McpScope.PROCESS) {
			Slot slot;
			synchronized (placement) {
				slot = assignment.get(name);
				if (slot == null) {
					slot = placeFor(principal);
					assignment.put(name, slot);
				}
			}
			AcpHarnessClient client = slot.client();
			assignment.putIfAbsent(name, slot);
			return client;
		}
		Slot slot = assignment.computeIfAbsent(name, n -> leastLoaded());
		AcpHarnessClient client = slot.client();
		assignment.putIfAbsent(name, slot);
		return client;
	}

	/**
	 * The connection an unnamed, throwaway turn should run on, and what to run when the
	 * turn is over.
	 *
	 * <p>
	 * Under {@link McpScope#PROCESS} the turn holds its process for its whole length: it
	 * takes no name, so without the hold the process would look idle to a second
	 * principal, who would restart it mid-turn.
	 */
	private Lease leaseForEphemeral(@Nullable SessionPrincipal principal) {
		requireOpen();
		if (mcpScope != McpScope.PROCESS) {
			return new Lease(leastLoaded().client(), () -> {
			});
		}
		Slot slot;
		synchronized (placement) {
			slot = placeFor(principal);
			slot.ephemeral.incrementAndGet();
		}
		try {
			return new Lease(slot.client(), slot.ephemeral::decrementAndGet);
		}
		catch (RuntimeException ex) {
			slot.ephemeral.decrementAndGet();
			throw ex;
		}
	}

	/**
	 * The connection for a session of {@code principal}'s, under
	 * {@link McpScope#PROCESS}: the least loaded of those already serving them, else an
	 * idle one, restarted first if it last served someone else. Called holding
	 * {@link #placement}.
	 *
	 * <p>
	 * The restart is not counted against {@code max-restarts}: nothing failed.
	 */
	private Slot placeFor(@Nullable SessionPrincipal principal) {
		Served who = new Served(principal);
		Slot slot = placeOrNull(who);
		if (slot == null) {
			sweep();
			slot = placeOrNull(who);
		}
		if (slot == null) {
			throw new AcpHarnessCapacityException("Runtime '" + runtimeId
					+ "' shares MCP servers across the sessions of "
					+ "a process, so each process serves one user at a time, and all " + pool.maxProcesses()
					+ " are serving others; close some sessions, or raise spring.ai.acp.harness.pool.max-processes");
		}
		if (slot.owner != null && !slot.owner.equals(who)) {
			logger.debug("Restarting connection {} to runtime '{}' before it serves another principal", slot.index,
					runtimeId);
			slot.recycle();
		}
		slot.owner = who;
		return slot;
	}

	private @Nullable Slot placeOrNull(Served who) {
		Slot best = null;
		int bestLoad = Integer.MAX_VALUE;
		for (Slot slot : slots) {
			if (slot.exhausted() || slot.owner == null || !slot.owner.equals(who)) {
				continue;
			}
			int load = slot.load();
			if (load < pool.maxSessionsPerProcess() && load < bestLoad) {
				best = slot;
				bestLoad = load;
			}
		}
		if (best != null) {
			return best;
		}
		Slot idle = null;
		for (Slot slot : slots) {
			if (slot.exhausted() || !idle(slot)) {
				continue;
			}
			if (slot.owner == null) {
				return slot;
			}
			if (idle == null) {
				idle = slot;
			}
		}
		return idle;
	}

	/** Holding no session, no name and no turn: free to serve another principal. */
	private boolean idle(Slot slot) {
		return slot.ephemeral.get() == 0 && !assignment.containsValue(slot) && slot.load() == 0;
	}

	/**
	 * The connection holding the fewest sessions.
	 *
	 * <p>
	 * Counting open sessions rather than assigned names is what makes throwaway turns
	 * count: they never take a name, but they do occupy the agent for the length of a
	 * turn, and a pool that ignored them would send every one of them to the same
	 * process.
	 */
	private Slot leastLoaded() {
		Slot best = null;
		int bestLoad = Integer.MAX_VALUE;
		for (Slot slot : slots) {
			if (slot.exhausted()) {
				continue;
			}
			int load = slot.load();
			if (load < bestLoad) {
				best = slot;
				bestLoad = load;
			}
		}
		if (best == null) {
			throw new AcpHarnessClientException("Every connection to runtime '" + runtimeId
					+ "' has exhausted its restart budget of " + pool.maxRestarts());
		}
		if (bestLoad >= pool.maxSessionsPerProcess()) {
			// The least loaded is full, so all of them are. One sweep, then say so
			// plainly.
			sweep();
			if (best.load() >= pool.maxSessionsPerProcess()) {
				throw new AcpHarnessCapacityException("Runtime '" + runtimeId + "' is holding its maximum of "
						+ pool.capacity() + " sessions (" + pool.maxProcesses() + " process(es) × "
						+ pool.maxSessionsPerProcess() + "); close some, or raise spring.ai.acp.harness.pool");
			}
		}
		return best;
	}

	private Stream<AcpHarnessClient> connected() {
		return slots.stream().map(Slot::connected).filter(Objects::nonNull);
	}

	/**
	 * Who a connection serves under {@link McpScope#PROCESS}: a principal, or nobody. A
	 * record so that nobody compares equal to nobody and unequal to everyone else.
	 */
	private record Served(@Nullable SessionPrincipal principal) {
	}

	/**
	 * Any usable connection, for the operations that are not about one session in
	 * particular.
	 */
	private AcpHarnessClient any() {
		requireOpen();
		return connected().findFirst().orElseGet(() -> leastLoaded().client());
	}

	/**
	 * Checked before any pool state is touched, and again by {@link Slot#client()} for a
	 * close that arrives after this.
	 */
	private void requireOpen() {
		if (closed.get()) {
			throw new AcpHarnessClientException("The pool for runtime '" + runtimeId + "' is closed");
		}
	}

	/**
	 * One connection's worth of the pool: at most one live {@link AcpHarnessClient}, and
	 * the budget for replacing it.
	 */
	private final class Slot {

		private final int index;

		private final Object lock = new Object();

		/**
		 * Atomic because {@link AcpHarnessClientPool#close()} takes it without
		 * {@link #lock}: see {@link #client()}.
		 */
		private final AtomicReference<@Nullable AcpHarnessClient> client = new AtomicReference<>();

		private int restarts;

		/**
		 * Under {@link McpScope#PROCESS}, the principal this connection serves or last
		 * served; null before its first session. Read and written holding
		 * {@link #placement}.
		 */
		private @Nullable Served owner;

		/** Unnamed turns in flight, under {@link McpScope#PROCESS}. */
		private final AtomicInteger ephemeral = new AtomicInteger();

		private Slot(int index) {
			this.index = index;
		}

		/** The live connection, or null when none is open. */
		private @Nullable AcpHarnessClient connected() {
			return client.get();
		}

		private int load() {
			AcpHarnessClient current = client.get();
			return current == null ? 0 : current.sessions().open().size();
		}

		private boolean exhausted() {
			return restarts > pool.maxRestarts();
		}

		/**
		 * The live connection, building or rebuilding it as needed.
		 *
		 * <p>
		 * Under a lock because two threads finding a dead connection at the same moment
		 * would otherwise start two agents and keep one, and the one they discarded would
		 * be a process nobody closes.
		 *
		 * <p>
		 * Closing the pool does not take that lock, so shutdown never waits on an agent
		 * that is slow to start. Instead the pool sets {@code closed} and then takes the
		 * connection, while this publishes the connection and then checks {@code closed}.
		 * At least one of them sees the other, and because taking is an atomic swap,
		 * exactly one of them ends up holding the connection to close.
		 */
		private AcpHarnessClient client() {
			synchronized (lock) {
				requireOpen();
				AcpHarnessClient current = client.get();
				if (current != null && current.isAlive()) {
					return current;
				}
				if (current != null) {
					logger.warn("Connection {} to runtime '{}' is no longer alive; replacing it", index, runtimeId);
					discard();
					restarts++;
					if (exhausted()) {
						throw new AcpHarnessClientException("Connection " + index + " to runtime '" + runtimeId
								+ "' has been replaced " + pool.maxRestarts() + " times and is being left down");
					}
				}
				AcpHarnessClient connected = connect.get();
				client.set(connected);
				if (closed.get()) {
					discard();
					requireOpen();
				}
				return connected;
			}
		}

		/**
		 * Closes the connection so the next use starts a fresh agent, without spending
		 * the restart budget.
		 */
		private void recycle() {
			synchronized (lock) {
				discard();
			}
		}

		private void discard() {
			AcpHarnessClient current = client.getAndSet(null);
			if (current == null) {
				return;
			}
			assignment.values().removeIf(slot -> slot == this);
			try {
				current.close();
			}
			catch (RuntimeException ex) {
				logger.debug("Closing connection {} to runtime '{}' failed", index, runtimeId, ex);
			}
		}

	}

	/**
	 * Buffers a prompt until it is run, because the connection cannot be chosen before
	 * the session name is known and {@code session(...)} may be called after
	 * {@code prompt()}.
	 */
	private final class PooledPromptSpec implements PromptSpec {

		private final List<String> text = new ArrayList<>();

		private @Nullable String sessionName;

		private AcpHarnessOptions options = AcpHarnessOptions.none();

		private @Nullable SessionPrincipal principal;

		private @Nullable Duration busyWait;

		@Override
		public PromptSpec session(String name) {
			this.sessionName = name;
			return this;
		}

		@Override
		public PromptSpec principal(@Nullable SessionPrincipal principal) {
			this.principal = principal;
			return this;
		}

		@Override
		public PromptSpec waitIfBusy(@Nullable Duration wait) {
			if (wait != null && wait.isNegative()) {
				throw new IllegalArgumentException("wait must not be negative but was " + wait);
			}
			this.busyWait = wait;
			return this;
		}

		@Override
		public PromptSpec user(String content) {
			text.add(content);
			return this;
		}

		@Override
		public PromptSpec options(@Nullable AcpHarnessOptions options) {
			this.options = options == null ? AcpHarnessOptions.none() : options;
			return this;
		}

		@Override
		public PromptSpec options(Consumer<AcpHarnessOptions.Builder> customizer) {
			AcpHarnessOptions.Builder builder = AcpHarnessOptions.builder();
			customizer.accept(builder);
			return options(builder.build());
		}

		@Override
		public AcpHarnessResponse call() {
			SessionPrincipal owner = owner();
			Lease lease = lease(owner);
			try {
				return delegate(lease.client(), owner).call();
			}
			finally {
				lease.release().run();
			}
		}

		@Override
		public AcpHarnessStream stream() {
			// Deferred so that choosing the connection, like everything else about the
			// turn, happens
			// on subscription rather than when the stream was described. The principal is
			// the
			// exception: it is read now, on the caller's thread, and carried in.
			SessionPrincipal owner = owner();
			return () -> Flux.defer(() -> {
				Lease lease = lease(owner);
				Flux<AcpHarnessEvent> events;
				try {
					events = delegate(lease.client(), owner).stream().events();
				}
				catch (RuntimeException ex) {
					lease.release().run();
					throw ex;
				}
				return events.doFinally(signal -> lease.release().run());
			});
		}

		private @Nullable SessionPrincipal owner() {
			return principal != null ? principal : currentPrincipal();
		}

		private Lease lease(@Nullable SessionPrincipal owner) {
			return sessionName == null ? leaseForEphemeral(owner) : new Lease(clientFor(sessionName, owner), () -> {
			});
		}

		private PromptSpec delegate(AcpHarnessClient client, @Nullable SessionPrincipal owner) {
			PromptSpec spec = client.prompt().principal(owner).waitIfBusy(busyWait);
			if (sessionName != null) {
				spec = spec.session(sessionName);
			}
			text.forEach(spec::user);
			return spec.options(options);
		}

	}

	/** A connection chosen for one turn, and what to run once the turn is over. */
	private record Lease(AcpHarnessClient client, Runnable release) {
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
		 * On the connection that has the source open, however busy the others are: the
		 * conversation to copy is in that process, up to the turn it may be running.
		 */
		@Override
		public AcpHarnessSession fork(String source, String name, @Nullable SessionPrincipal principal,
				AcpHarnessOptions options) {
			requireOpen();
			AcpHarnessClient client;
			synchronized (placement) {
				Slot slot = assignment.get(source);
				client = slot == null ? null : slot.connected();
				if (slot == null || client == null || !client.isAlive() || client.session(source) == null) {
					throw new IllegalStateException("Session '" + source + "' is not open, so it cannot be forked");
				}
				if (slot.load() >= pool.maxSessionsPerProcess()) {
					throw new AcpHarnessCapacityException("The process holding session '" + source
							+ "' has its maximum of " + pool.maxSessionsPerProcess()
							+ " sessions, and a fork must share it; close some, or raise "
							+ "spring.ai.acp.harness.pool.max-sessions-per-process");
				}
				if (assignment.putIfAbsent(name, slot) != null) {
					throw new IllegalStateException(
							"Session '" + name + "' is already open; choose another name for the fork");
				}
			}
			try {
				return client.sessions().fork(source, name, principal, options);
			}
			catch (RuntimeException ex) {
				assignment.remove(name);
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
			Slot slot = held == null ? null : assignment.get(held.name());
			AcpHarnessClient client = slot == null ? null : slot.connected();
			if (held == null || client == null) {
				any().sessions().delete(sessionId);
				return;
			}
			client.sessions().delete(sessionId);
			assignment.remove(held.name(), slot);
		}

		@Override
		public void close(String name) {
			Slot slot = assignment.remove(name);
			AcpHarnessClient client = slot == null ? null : slot.connected();
			if (client != null) {
				client.sessions().close(name);
			}
		}

		@Override
		public List<AcpHarnessSession> open() {
			return connected().flatMap(client -> client.sessions().open().stream()).toList();
		}

		@Override
		public @Nullable AcpHarnessSession find(String name) {
			return session(name);
		}

		@Override
		public boolean supports(Operation operation) {
			return any().sessions().supports(operation);
		}

	}

}
