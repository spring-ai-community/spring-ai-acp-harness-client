package org.springaicommunity.acp.harness.client;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.ConfigResolver;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.mcp.McpAccess;
import org.springaicommunity.acp.harness.observation.AcpHarnessObservations;
import org.springaicommunity.acp.harness.runtime.AcpHarnessNotice;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime.PortableOption;
import org.springaicommunity.acp.harness.session.AcpHarnessSession;
import org.springaicommunity.acp.harness.session.AcpHarnessSessions;
import org.springaicommunity.acp.harness.session.DefaultAcpHarnessSessions;
import org.springaicommunity.acp.harness.session.SessionPrincipal;
import org.springaicommunity.acp.harness.session.SessionPrincipalResolver;
import org.springaicommunity.acp.harness.session.SessionLifecycle;
import org.springaicommunity.acp.harness.session.SessionRegistry;
import org.springaicommunity.acp.harness.turn.AcpHarnessTurn;
import org.springaicommunity.acp.harness.turn.UpdateMapping;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Flux;

/**
 * The default {@link AcpHarnessClient}: one agent connection, many named sessions.
 */
public final class DefaultAcpHarnessClient implements AcpHarnessClient {

	private static final Logger logger = LoggerFactory.getLogger(DefaultAcpHarnessClient.class);

	private final AgentConnection agent;

	private final AcpHarnessRuntime runtime;

	private final AcpHarnessSettings settings;

	private final SessionRegistry sessions = new SessionRegistry();

	private final SessionLifecycle lifecycle;

	private final AcpHarnessSessions sessionOperations;

	/**
	 * Each session's MCP servers as the agent is to see them; owns the loopback proxy, if
	 * any.
	 */
	private final McpAccess mcpAccess;

	private final AcpHarnessTurn turn;

	private final AtomicBoolean closed = new AtomicBoolean();

	/**
	 * How each session's out-of-turn updates are mapped, kept per session because the
	 * mapping remembers the tool calls it reported as a plan. Weak, so a session the
	 * registry has forgotten takes its mapping with it.
	 */
	private final Map<AcpHarnessSession, UpdateMapping> unpromptedMappings = Collections
		.synchronizedMap(new WeakHashMap<>());

	DefaultAcpHarnessClient(AgentConnection agent) {
		this.agent = agent;
		this.runtime = agent.runtime();
		this.settings = agent.settings();
		this.mcpAccess = new McpAccess(settings.mcp().credentials(), settings.timeout(),
				runtime.mcpRequestFilters(settings), runtime.mcpScope());
		ConfigResolver resolver = new ConfigResolver(runtime, settings.onUnsupported());
		this.lifecycle = new SessionLifecycle(agent.acp(), runtime.id(), settings,
				agent.initialized().agentCapabilities(), sessions, mcpAccess, agent.mcpFailures(),
				(session, effective) -> resolver.applyIfChanged(agent.acp(), session, effective));
		this.sessionOperations = new DefaultAcpHarnessSessions(agent.acp(), runtime.id(), settings, sessions,
				lifecycle);
		this.turn = AcpHarnessTurn.on(AcpHarnessTurn.Context.of(agent.acp(), agent.router())
			.withObservations(agent.observations())
			.withPlanTool(runtime::planOf)
			.withSubagents(runtime::writtenBySubagent)
			.withPermissions(agent.permissions()));
		agent.router().whenNoTurn(this::deliverUnprompted);
	}

	/**
	 * Hands an update that arrived while no turn was running to its session's
	 * subscribers, mapped as a turn's would be. Dropped for a session this client does
	 * not have open: one already closed here, or one being loaded under another name.
	 */
	private void deliverUnprompted(String sessionId, AcpSchema.SessionUpdate update) {
		AcpHarnessSession session = sessions.findBySessionId(sessionId);
		if (session == null) {
			logger.trace("No open session {}; dropping update", sessionId);
			return;
		}
		AcpHarnessEvent event = unpromptedMappings
			.computeIfAbsent(session, s -> new UpdateMapping(runtime::planOf, runtime::writtenBySubagent))
			.map(update);
		if (event instanceof AcpHarnessEvent.ConfigChanged changed) {
			session.configOptions(changed.options());
		}
		if (event != null) {
			session.unprompted(event);
		}
	}

	@Override
	public List<AcpHarnessNotice> notices() {
		return agent.notices();
	}

	@Override
	public boolean isAlive() {
		return !closed.get() && agent.isAlive();
	}

	@Override
	public int protocolVersion() {
		return agent.protocolVersion();
	}

	@Override
	public @Nullable AcpHarnessInfo harnessInfo() {
		return AcpHarnessInfo.from(agent.initialized().agentInfo());
	}

	@Override
	public AcpHarnessSessions sessions() {
		return sessionOperations;
	}

	@Override
	public PromptSpec prompt() {
		return new DefaultPromptSpec();
	}

	@Override
	public String runtimeId() {
		return runtime.id();
	}

	@Override
	public void close() {
		if (!closed.compareAndSet(false, true)) {
			return;
		}
		lifecycle.closeAll();
		try {
			agent.acp().closeGracefully().block(Duration.ofSeconds(10));
		}
		catch (RuntimeException ex) {
			logger.debug("Graceful close did not complete cleanly", ex);
		}
		finally {
			mcpAccess.close();
			agent.onClose().run();
		}
	}

	@Override
	public void evictIdleSessions() {
		lifecycle.closeIdle(settings.sessionTtl());
	}

	@Override
	public AcpHarnessSession openSession(String name) {
		return openSession(name, currentPrincipal());
	}

	@Override
	public AcpHarnessSession openSession(String name, @Nullable SessionPrincipal principal) {
		return lifecycle.open(name, principal);
	}

	/**
	 * Asked on the caller's thread, never later: see {@link SessionPrincipalResolver}.
	 */
	private @Nullable SessionPrincipal currentPrincipal() {
		return settings.mcp().principals().current();
	}

	private final class DefaultPromptSpec implements PromptSpec {

		private final StringBuilder text = new StringBuilder();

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
			if (content != null && !content.isEmpty()) {
				if (!text.isEmpty()) {
					text.append('\n');
				}
				text.append(content);
			}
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
			StringBuilder content = new StringBuilder();
			AtomicReference<AcpHarnessEvent.Completed> completion = new AtomicReference<>();
			AtomicReference<Throwable> failure = new AtomicReference<>();

			stream().events().doOnNext(event -> {
				switch (event) {
					case AcpHarnessEvent.Text t -> content.append(t.text());
					case AcpHarnessEvent.Completed c -> completion.set(c);
					case AcpHarnessEvent.Failed f -> failure.set(f.cause());
					default -> {
					}
				}
			}).blockLast();

			if (failure.get() != null) {
				throw new AcpHarnessClientException("Agent turn failed", failure.get());
			}
			if (completion.get() == null) {
				// Would mean the terminal-event contract was broken upstream.
				throw new AcpHarnessClientException("Agent turn ended without a terminal event");
			}
			return new DefaultAcpHarnessResponse(content.toString(), completion.get());
		}

		@Override
		public AcpHarnessStream stream() {
			if (text.isEmpty()) {
				throw new IllegalStateException("prompt is empty; call user(...) before call() or stream()");
			}
			AcpHarnessSettings effective = settings.merge(options);
			// Resolved now, on the caller's thread, not inside the deferred turn below.
			SessionPrincipal owner = principal != null ? principal : currentPrincipal();
			String named = sessionName;
			boolean ephemeral = named == null;
			Duration wait = busyWait != null ? busyWait : effective.timeout();
			List<AcpSchema.ContentBlock> prompt = List.of(new AcpSchema.TextContent(text.toString()));

			Flux<AcpHarnessEvent> events = Flux.defer(() -> {
				// Named per subscription, so subscribing twice is two throwaway turns.
				String name = named != null ? named : "turn-" + UUID.randomUUID();
				SessionLifecycle.Opened opened = lifecycle.resolve(name, effective, owner);
				AcpHarnessSession session = opened.session();
				try {
					beginTurn(session, wait);
				}
				catch (RuntimeException ex) {
					if (ephemeral) {
						lifecycle.closeWithoutWaiting(name);
					}
					throw ex;
				}
				try {
					// Only now: before the permit, this would change the options of the
					// turn being waited for. A turn with per-request overrides
					// re-negotiates; an unchanged one does not.
					lifecycle.configure(opened, effective);
				}
				catch (RuntimeException ex) {
					session.endTurn();
					throw ex;
				}
				// From here the turn releases the permit, and not always when the caller
				// hears the turn is over: a cancelled or timed-out turn keeps the
				// session until the agent has finished with it.
				return turn.prompt(session, prompt, effective.timeout(), turnContext(session, effective, ephemeral))
					.doFinally(signal -> {
						if (ephemeral) {
							lifecycle.closeWithoutWaiting(name);
						}
					});
			});
			return new DefaultAcpHarnessStream(events);
		}

		private void beginTurn(AcpHarnessSession session, Duration wait) {
			if (!SessionLifecycle.acquireTurn(session, wait)) {
				throw new AcpHarnessSessionBusyException(
						wait.isZero() ? "Session '" + session.name() + "' is busy with another turn"
								: "Session '" + session.name() + "' is busy with another turn after " + wait);
			}
		}

	}

	/**
	 * What an observation is told about this turn.
	 *
	 * <p>
	 * The model reported is the one the session is <em>really</em> using, and the order
	 * the three sources are tried in is the whole point. The negotiated tier's applied
	 * value first; then what the agent says it is currently set to, for the common case
	 * where the application asked for no model at all and the agent is running its own
	 * default; and only then the request. A dashboard grouped by the model an application
	 * asked for, while {@code on-unsupported: warn} quietly ran it on another, would be
	 * worse than having no dashboard — and one that said "unknown" for every application
	 * that never set {@code spring.ai.acp.harness.model} would be worse still.
	 */
	private static AcpHarnessObservations.TurnContext turnContext(AcpHarnessSession session,
			AcpHarnessSettings effective, boolean ephemeral) {
		String model = session.configuration().applied(PortableOption.MODEL);
		if (model == null) {
			model = currentModelOf(session);
		}
		if (model == null) {
			model = effective.model();
		}
		return new AcpHarnessObservations.TurnContext(effective.runtime(), session.name(), model, ephemeral);
	}

	/**
	 * The model the agent says this session is set to, or null when it advertises none.
	 *
	 * <p>
	 * Matched by the portable {@code model} category as well as the id, because that pair
	 * is all ACP standardizes — an adapter's candidate ids belong to the resolver, and a
	 * tag is not worth threading one through for.
	 */
	private static @Nullable String currentModelOf(AcpHarnessSession session) {
		AcpSchema.SessionConfigSelect select = session.advertised().select("model", "model");
		String current = select == null ? null : select.currentValue();
		return current == null || current.isBlank() ? null : current;
	}

	private record DefaultAcpHarnessResponse(String content,
			AcpHarnessEvent.Completed completion) implements AcpHarnessResponse {
	}

	private record DefaultAcpHarnessStream(Flux<AcpHarnessEvent> events) implements AcpHarnessStream {
	}

	@Override
	public @Nullable AcpHarnessSession session(String name) {
		return sessions.find(name);
	}

	@Override
	public Flux<AcpHarnessEvent> unprompted(String name) {
		return unprompted(name, currentPrincipal());
	}

	@Override
	public Flux<AcpHarnessEvent> unprompted(String name, @Nullable SessionPrincipal principal) {
		AcpHarnessSession session = sessions.find(name);
		if (session == null) {
			throw new IllegalStateException(
					"No session named '" + name + "' is open; open it, or run a turn in it, before listening to it");
		}
		return session.unprompted(principal);
	}

}
