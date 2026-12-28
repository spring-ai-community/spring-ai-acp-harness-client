package org.springaicommunity.acp.harness.session;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.config.AdvertisedSessionConfig;
import org.springaicommunity.acp.harness.config.OriginalValue;
import org.springaicommunity.acp.harness.config.SessionConfiguration;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * One ACP conversation: the caller's stable name, the agent's issued id, and the turn
 * permit that keeps them honest.
 *
 * <p>
 * The permit is a {@link Semaphore} rather than a lock because a turn is acquired on the
 * calling thread and released on whichever Reactor thread delivers the terminal event. A
 * {@code ReentrantLock} would throw when the releasing thread is not the owner.
 */
public final class AcpHarnessSession {

	private final String name;

	private final String sessionId;

	private final Semaphore turnPermit = new Semaphore(1);

	private final AtomicReference<Instant> lastUsed = new AtomicReference<>(Instant.now());

	private final AtomicReference<List<AcpSchema.SessionConfigOption>> configOptions = new AtomicReference<>(List.of());

	private final AtomicReference<AdvertisedSessionConfig> advertised = new AtomicReference<>(
			AdvertisedSessionConfig.empty());

	private final AtomicReference<SessionConfiguration> configuration = new AtomicReference<>(
			SessionConfiguration.empty());

	private final AtomicReference<List<OriginalValue>> originals = new AtomicReference<>(List.of());

	private final @Nullable SessionPrincipal principal;

	/**
	 * Whatever must end with the session: today, its MCP proxy routes. Run at most once.
	 */
	private final AtomicReference<@Nullable Runnable> release;

	/**
	 * What the agent sends on this session while no turn is running, to whoever is
	 * listening when it arrives. Completed when the session is released.
	 */
	private final Sinks.Many<AcpHarnessEvent> unprompted = Sinks.many().multicast().directBestEffort();

	AcpHarnessSession(String name, String sessionId) {
		this(name, sessionId, null, null);
	}

	AcpHarnessSession(String name, String sessionId, @Nullable SessionPrincipal principal, @Nullable Runnable release) {
		this.name = name;
		this.sessionId = sessionId;
		this.principal = principal;
		this.release = new AtomicReference<>(release);
	}

	public String name() {
		return name;
	}

	public String sessionId() {
		return sessionId;
	}

	/** Who this session was opened for; null for a session opened on nobody's behalf. */
	public @Nullable SessionPrincipal principal() {
		return principal;
	}

	/**
	 * Whether a caller acting for {@code candidate} (null for nobody) may use this
	 * session.
	 */
	boolean belongsTo(@Nullable SessionPrincipal candidate) {
		return Objects.equals(principal, candidate);
	}

	/**
	 * Lets go of what this session held beyond the agent: its MCP proxy routes, so the
	 * URLs the agent was given stop working. Called by the registry whenever it forgets
	 * the session, by whichever path; idempotent because there are several.
	 */
	void release() {
		Runnable pending = release.getAndSet(null);
		if (pending != null) {
			pending.run();
		}
		unprompted.tryEmitComplete();
	}

	/**
	 * What the agent sends on this session while no turn is running there, for a caller
	 * acting for {@code caller} (null for nobody).
	 *
	 * <p>
	 * An agent may write to a session nobody prompted: OpenCode 2.3 runs a turn of its
	 * own when a background subagent reports back after the turn that started it has
	 * ended, and streams the agent's reply then. Those updates arrive here, mapped as a
	 * turn's are, and are delivered to whoever is subscribed when they arrive; with
	 * nobody subscribed they are dropped.
	 *
	 * <p>
	 * Never emits a terminal event: the agent says when such a turn starts or ends in no
	 * way the protocol defines. Completes when the session is closed or forgotten.
	 * @throws SessionOwnershipException if the session belongs to someone else
	 */
	public Flux<AcpHarnessEvent> unprompted(@Nullable SessionPrincipal caller) {
		if (!belongsTo(caller)) {
			throw new SessionOwnershipException(name);
		}
		return unprompted.asFlux();
	}

	/**
	 * Delivers an event the agent sent while no turn was running. Called by the client,
	 * on the transport's inbound thread.
	 */
	public void unprompted(AcpHarnessEvent event) {
		touch();
		unprompted.tryEmitNext(event);
	}

	/**
	 * What the agent advertised when this session was created: the options it will
	 * accept, and the values it has for each. Read by {@code ConfigResolver} before it
	 * sets anything.
	 */
	public AdvertisedSessionConfig advertised() {
		return advertised.get();
	}

	public void advertised(@Nullable AdvertisedSessionConfig config) {
		AdvertisedSessionConfig resolved = config == null ? AdvertisedSessionConfig.empty() : config;
		advertised.set(resolved);
		configOptions.set(resolved.configOptions());
	}

	/**
	 * What the negotiated tier actually managed to apply. An application that asked for a
	 * model and got {@code on-unsupported: warn} can find out here which model it is
	 * really talking to.
	 */
	public SessionConfiguration configuration() {
		return configuration.get();
	}

	public void configuration(@Nullable SessionConfiguration resolved) {
		configuration.set(resolved == null ? SessionConfiguration.empty() : resolved);
	}

	/**
	 * What the options this client has set were before it set them, so that a turn's own
	 * options can be undone for the next turn. Kept by {@code ConfigResolver}.
	 */
	public List<OriginalValue> originals() {
		return originals.get();
	}

	public void originals(List<OriginalValue> values) {
		originals.set(List.copyOf(values));
	}

	/**
	 * The agent's current configuration, as last observed. Seeded from
	 * {@link #advertised()} and refreshed by every {@code session/set_config_option}
	 * response and {@code config_option_update}.
	 */
	public List<AcpSchema.SessionConfigOption> configOptions() {
		return configOptions.get();
	}

	public void configOptions(@Nullable List<AcpSchema.SessionConfigOption> options) {
		configOptions.set(options == null ? List.of() : List.copyOf(options));
	}

	/**
	 * Claims the right to run a turn.
	 * @return true if the permit was acquired within the timeout
	 */
	public boolean tryBeginTurn(Duration timeout) throws InterruptedException {
		boolean acquired = turnPermit.tryAcquire(timeout.toMillis(), TimeUnit.MILLISECONDS);
		if (acquired) {
			touch();
		}
		return acquired;
	}

	/**
	 * Releases the turn permit. Idempotent: a turn can end through several paths — normal
	 * completion, error, timeout, cancellation — and releasing twice would hand out two
	 * permits.
	 */
	public void endTurn() {
		touch();
		synchronized (turnPermit) {
			if (turnPermit.availablePermits() == 0) {
				turnPermit.release();
			}
		}
	}

	public boolean idleSince(Instant cutoff) {
		return lastUsed.get().isBefore(cutoff) && turnPermit.availablePermits() == 1;
	}

	private void touch() {
		lastUsed.set(Instant.now());
	}

}
