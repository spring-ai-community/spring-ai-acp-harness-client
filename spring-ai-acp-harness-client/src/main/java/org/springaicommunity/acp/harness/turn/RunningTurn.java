package org.springaicommunity.acp.harness.turn;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.observation.AcpHarnessObservations;
import org.springaicommunity.acp.harness.session.DefaultAcpHarnessSession;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * One turn, from its prompt to the moment the next turn may have the session.
 *
 * <p>
 * It is in one of three states, and each thing that must happen once hangs on one
 * transition, so whichever of the agent, the clock and the consumer gets there first does
 * it and the others find it done:
 *
 * <ul>
 * <li>{@code RUNNING} to {@code ENDED}: the agent answered the prompt, or failed to. The
 * session is handed on and the terminal event emitted.</li>
 * <li>{@code RUNNING} to {@code WINDING_DOWN}: the turn timed out, or its consumer left.
 * The agent is told to stop, and what it still sends is dropped. A consumer still there
 * gets its terminal event now.</li>
 * <li>{@code WINDING_DOWN} to {@code ENDED}: the agent answered after all, or was given
 * up on. The session is handed on.</li>
 * </ul>
 */
final class RunningTurn {

	private static final Logger logger = LoggerFactory.getLogger(RunningTurn.class);

	private enum State {

		RUNNING, WINDING_DOWN, ENDED

	}

	private final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);

	private final AcpHarnessTurn.Context context;

	private final DefaultAcpHarnessSession session;

	private final String sessionId;

	private final FluxSink<AcpHarnessEvent> sink;

	private final AcpHarnessObservations.TurnRecording recording;

	/** The runtime's view of this turn's updates: its plan tool, its subagents. */
	private final UpdateMapping mapping;

	/** One reference, because the router unregisters by identity. */
	private final Consumer<AcpSchema.SessionUpdate> listener = this::receive;

	/**
	 * The agent's answer, kept apart from the turn's view of it: the timeout gives up on
	 * the answer without cancelling the request, so a timed-out turn can still wait for
	 * the agent to finish.
	 */
	private final Sinks.One<AcpSchema.PromptResponse> answer = Sinks.one();

	/** The request itself. Disposing it withdraws it. */
	private final Disposable.Swap request = Disposables.swap();

	RunningTurn(AcpHarnessTurn.Context context, DefaultAcpHarnessSession session, FluxSink<AcpHarnessEvent> sink,
			AcpHarnessObservations.TurnRecording recording) {
		this.context = context;
		this.session = session;
		this.sessionId = session.sessionId();
		this.sink = sink;
		this.recording = recording;
		this.mapping = new UpdateMapping(context.planTool(), context.subagents());
	}

	void start(List<AcpSchema.ContentBlock> content, Duration timeout) {
		try {
			context.router().register(sessionId, listener);
		}
		catch (RuntimeException ex) {
			// Not unregistered here: the registration that exists belongs to another
			// turn. The permit is the caller's, acquired for this turn, so it goes back.
			recording.failed("registration", ex);
			session.endTurn();
			sink.next(new AcpHarnessEvent.Failed(ex));
			sink.complete();
			return;
		}
		request.update(context.client()
			.prompt(new AcpSchema.PromptRequest(sessionId, content))
			.subscribe(answer::tryEmitValue, answer::tryEmitError, answer::tryEmitEmpty));
		Disposable outcome = answer.asMono()
			.switchIfEmpty(Mono.error(() -> new IllegalStateException("The agent answered the prompt with nothing")))
			.timeout(timeout)
			.subscribe(response -> end(new AcpHarnessEvent.Completed(response.stopReason())), error -> {
				if (error instanceof TimeoutException) {
					timedOut(error);
				}
				else {
					end(new AcpHarnessEvent.Failed(error));
				}
			});
		sink.onCancel(this::abandoned);
		sink.onDispose(outcome);
	}

	private void receive(AcpSchema.SessionUpdate update) {
		if (state.get() != State.RUNNING) {
			logger.trace("Session {} is winding down a cancelled turn; dropping update", sessionId);
			return;
		}
		AcpHarnessEvent event = mapping.map(update);
		if (event != null) {
			record(event);
			sink.next(event);
		}
	}

	/**
	 * The agent is done: hands the session on, then emits the terminal event.
	 *
	 * <p>
	 * The order of those two is load-bearing, and getting it wrong is a race that only
	 * shows up under a fast agent. {@code FluxCreate} runs the downstream's
	 * {@code onComplete} before it runs the sink's {@code onDispose} — so a caller
	 * blocking on this turn is released, and can start the next one, while the
	 * registration for this turn is still in the router. The next turn's {@code register}
	 * then finds the session occupied and fails with "already has an active turn", for a
	 * turn that had finished. Releasing before the sink completes closes that window.
	 *
	 * <p>
	 * Nothing is lost by releasing first: an update arriving after the turn's stop reason
	 * does not belong to this turn.
	 */
	private void end(AcpHarnessEvent terminal) {
		if (state.compareAndSet(State.RUNNING, State.ENDED)) {
			release();
			emit(terminal);
		}
	}

	/** Over for the consumer now, and for the agent when it has stopped. */
	private void timedOut(Throwable timeout) {
		if (state.compareAndSet(State.RUNNING, State.WINDING_DOWN)) {
			windDown();
			emit(new AcpHarnessEvent.Failed(timeout));
		}
	}

	/**
	 * The consumer is gone, so no terminal event can be delivered to it — but something
	 * is still counting, and a turn that vanished from the metrics would be the one worth
	 * knowing about.
	 */
	private void abandoned() {
		if (state.compareAndSet(State.RUNNING, State.WINDING_DOWN)) {
			recording.failed("cancelled", null);
			windDown();
		}
	}

	/**
	 * Tells the agent to stop work nobody is listening to any more, and hands the session
	 * on once it has answered the cancelled prompt, or once the grace has passed without
	 * an answer.
	 *
	 * <p>
	 * The cancel is fire-and-forget by necessity — the turn is already over for the
	 * consumer, so there is nobody left to report an error to — but it must be sent, or
	 * the agent keeps burning tokens.
	 *
	 * <p>
	 * The answer is the agent's own statement that it has stopped: ACP requires every
	 * update for the cancelled turn to come before it, and the SDK hands each one to the
	 * router before it completes the prompt, so nothing of this turn can reach the next.
	 * An agent that never answers is given up on, and its request is withdrawn — which in
	 * acp-core 0.80.0 also sends {@code $/cancel_request} and forgets the request — so it
	 * cannot hold the session for good.
	 */
	private void windDown() {
		context.client()
			.cancel(new AcpSchema.CancelNotification(sessionId))
			.subscribe(null, ex -> logger.debug("Failed to cancel session {}", sessionId, ex));
		context.permissions().withdraw(sessionId);
		answer.asMono().timeout(context.cancelGrace()).subscribe(response -> settled(), error -> {
			if (error instanceof TimeoutException) {
				logger.debug("Session {} did not answer its cancelled prompt within {}; handing it on", sessionId,
						context.cancelGrace());
				request.dispose();
			}
			settled();
		}, this::settled);
	}

	private void settled() {
		if (state.compareAndSet(State.WINDING_DOWN, State.ENDED)) {
			release();
		}
	}

	/**
	 * Hands the session to the next turn: out of the router first, so that turn's
	 * register finds it free, then the permit. Only on the way to {@code ENDED}, so once.
	 */
	private void release() {
		context.router().unregister(sessionId, listener);
		// Answers anything still pending — an agent that answered its prompt with a
		// question open, or died with one — and lets the next turn's be asked.
		context.permissions().withdraw(sessionId);
		context.permissions().reopen(sessionId);
		session.endTurn();
	}

	private void emit(AcpHarnessEvent terminal) {
		if (terminal instanceof AcpHarnessEvent.Failed failed) {
			logger.debug("Turn failed", failed.cause());
			recording.failed(reasonOf(failed.cause()), failed.cause());
		}
		else if (terminal instanceof AcpHarnessEvent.Completed completed) {
			recording.completed(completed.reason() == null ? null : tagOf(completed.reason().value()));
		}
		sink.next(terminal);
		sink.complete();
	}

	/**
	 * Feeds the recording everything it counts, and the session what the agent says of
	 * its configuration, leaving the events themselves untouched.
	 */
	private void record(AcpHarnessEvent event) {
		switch (event) {
			case AcpHarnessEvent.ToolCallStarted started -> recording.toolCallStarted(started.id(), started.title(),
					started.kind() == null ? null : started.kind().name(), tagOf(started.status().value()));
			case AcpHarnessEvent.ToolCallUpdated updated -> recording.toolCallUpdated(updated.id(),
					updated.status() == null ? null : tagOf(updated.status().value()));
			case AcpHarnessEvent.ConfigChanged changed -> session.configOptions(changed.options());
			case AcpHarnessEvent.UsageUpdated usage ->
				recording.usage(usage.contextUsed(), usage.contextSize(), usage.costAmount(), usage.costCurrency());
			default -> {
			}
		}
	}

	/**
	 * A stop reason or tool call status as an observation tag: its wire value in upper
	 * case, the form these tags took while acp-core modelled them as enums
	 * ({@code end_turn} is {@code END_TURN}), so dashboards built on them keep working.
	 */
	private static String tagOf(String wireValue) {
		return wireValue.toUpperCase(Locale.ROOT);
	}

	/**
	 * A low-cardinality name for why a turn failed.
	 *
	 * <p>
	 * An exception message names a session id, a model or a path, and a tag that carries
	 * one turns a counter into a leak. The class name is the fact worth grouping by.
	 */
	private static String reasonOf(@Nullable Throwable cause) {
		return cause == null ? "unknown" : cause.getClass().getSimpleName();
	}

}
