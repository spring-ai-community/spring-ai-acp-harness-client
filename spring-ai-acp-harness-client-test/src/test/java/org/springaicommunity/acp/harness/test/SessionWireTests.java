package org.springaicommunity.acp.harness.test;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springaicommunity.acp.harness.AcpHarnessClientException;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.client.AcpHarnessClientPool;
import org.springaicommunity.acp.harness.client.AcpHarnessSessionBusyException;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.OnUnsupported;
import org.springaicommunity.acp.harness.config.PoolSettings;
import org.springaicommunity.acp.harness.config.UnsupportedAcpHarnessOptionException;
import org.springaicommunity.acp.harness.session.AcpHarnessSession;
import org.springaicommunity.acp.harness.session.DefaultAcpHarnessSession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Opening, sharing and ending named and throwaway sessions.
 */
class SessionWireTests extends WireTestSupport {

	private static void assertBusySessionFailsAtOnce(ScriptedAcpAgent agent, AcpHarnessClient client) throws Exception {
		java.util.concurrent.CompletableFuture<AcpHarnessClient.AcpHarnessResponse> first = java.util.concurrent.CompletableFuture
			.supplyAsync(() -> client.prompt().session("shared").user("one").call());
		Awaits.until(() -> agent.prompts() == 1, LIMIT);

		org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(1),
				() -> assertThatThrownBy(
						() -> client.prompt().session("shared").user("two").waitIfBusy(Duration.ZERO).call())
					.isInstanceOf(AcpHarnessSessionBusyException.class));

		assertThat(first.get(10, java.util.concurrent.TimeUnit.SECONDS).content()).isEqualTo("ok");
		assertThat(agent.prompts()).isEqualTo(1);
	}

	@Test
	void aThrowawayTurnThatCannotBeConfiguredLeavesNoSessionBehind() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.select("model", "model", "a", "a")
			.sessionOperations("close")
			.build();
				AcpHarnessClient client = connect(agent,
						settings().model("made-up").onUnsupported(OnUnsupported.FAIL).build())) {

			assertThatThrownBy(() -> client.prompt("hi").call())
				.isInstanceOf(UnsupportedAcpHarnessOptionException.class);

			assertThat(client.sessions().open()).isEmpty();
			assertThat(agent.methods()).contains("session/close");
		}
	}

	/**
	 * Each failure took a place in the pool until its TTL, so failures became refusals.
	 */
	@Test
	void failedThrowawayTurnsDoNotFillThePool() {
		AcpHarnessSettings settings = settings().model("made-up")
			.onUnsupported(OnUnsupported.FAIL)
			.pool(new PoolSettings(1, 2, PoolSettings.DEFAULT_MAX_RESTARTS))
			.build();
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().select("model", "model", "a", "a").build();
				AcpHarnessClient pool = new AcpHarnessClientPool("scripted", settings,
						() -> connect(agent, settings))) {

			for (int i = 0; i < 4; i++) {
				assertThatThrownBy(() -> pool.prompt("hi").call())
					.isInstanceOf(UnsupportedAcpHarnessOptionException.class);
			}
			assertThat(pool.sessions().open()).isEmpty();
		}
	}

	@Test
	void aNamedSessionSurvivesATurnThatCannotBeConfigured() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.select("model", "model", "a", "a")
			.sessionOperations("close")
			.build(); AcpHarnessClient client = connect(agent, settings().onUnsupported(OnUnsupported.FAIL).build())) {
			client.openSession("kept");

			assertThatThrownBy(() -> client.prompt()
				.session("kept")
				.user("hi")
				.options(options -> options.model("made-up"))
				.call()).isInstanceOf(UnsupportedAcpHarnessOptionException.class);

			assertThat(client.session("kept")).isNotNull();
			assertThat(agent.methods()).doesNotContain("session/close");
		}
	}

	@Test
	void newNamedSessionsThatCannotBeConfiguredDoNotFillThePool() {
		AcpHarnessSettings settings = settings().model("made-up")
			.onUnsupported(OnUnsupported.FAIL)
			.pool(new PoolSettings(1, 2, PoolSettings.DEFAULT_MAX_RESTARTS))
			.build();
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().select("model", "model", "a", "a").build();
				AcpHarnessClient pool = new AcpHarnessClientPool("scripted", settings,
						() -> connect(agent, settings))) {

			for (int i = 0; i < 4; i++) {
				String name = "conversation-" + i;
				assertThatThrownBy(() -> pool.prompt().session(name).user("hi").call())
					.isInstanceOf(UnsupportedAcpHarnessOptionException.class);
			}
			assertThat(pool.sessions().open()).isEmpty();
		}
	}

	@Test
	void aNameWhoseFirstOpenFailedCanBeRetried() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().select("model", "model", "a", "a").reply("ok").build();
				AcpHarnessClient client = connect(agent, settings().onUnsupported(OnUnsupported.FAIL).build())) {

			assertThatThrownBy(
					() -> client.prompt().session("s").user("hi").options(options -> options.model("made-up")).call())
				.isInstanceOf(UnsupportedAcpHarnessOptionException.class);

			assertThat(client.prompt().session("s").user("hi").call().content()).isEqualTo("ok");
			assertThat(agent.newSessions()).hasSize(2);
			assertThat(client.sessions().open()).hasSize(1);
		}
	}

	/**
	 * A cancelled turn on {@code boundedElastic} interrupts the thread waiting on
	 * {@code session/new}; the answer still comes, and names a session.
	 */
	@Test
	void aSessionNewAnsweredAfterTheCallerWasInterruptedIsClosedWhenItArrives() throws Exception {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.newSessionDelay(Duration.ofMillis(500))
			.sessionOperations("close")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {
			java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
			Thread caller = new Thread(() -> {
				Thread.currentThread().interrupt();
				try {
					client.openSession("s");
				}
				catch (RuntimeException ex) {
					failure.set(ex);
				}
			});
			caller.start();
			caller.join();

			assertThat(failure.get()).isInstanceOf(AcpHarnessClientException.class).hasMessageContaining("Interrupted");
			assertThat(client.session("s")).isNull();
			Awaits.until(() -> agent.methods().contains("session/close"), LIMIT);
			assertThat(agent.newSessions()).hasSize(1);
		}
	}

	/**
	 * The SDK drops an answer that comes after its timeout, so no close can follow. The
	 * timeout bounds every request, the handshake inside {@code connect} included, so it
	 * is kept well above what a cold JVM needs for those.
	 */
	@Test
	void aSessionNewNotAnsweredInTimeFailsAsAClientError() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().newSessionDelay(Duration.ofSeconds(3)).build();
				AcpHarnessClient client = connect(agent, settings().timeout(Duration.ofSeconds(1)).build())) {

			assertThatThrownBy(() -> client.openSession("s")).isInstanceOf(AcpHarnessClientException.class)
				.hasMessageContaining("did not answer session/new");
			assertThat(client.session("s")).isNull();
		}
	}

	/**
	 * It must not take down the session of the subscriber that is mid-turn. acp-core
	 * delivers the answer to {@code session/new} on its own thread, so the interrupt
	 * lands in the wait for that answer: the second subscriber gives up on the open, and
	 * the session the agent creates anyway is closed when its answer arrives.
	 */
	@Test
	void aSecondSubscriberThatFailsLeavesTheFirstTurnAlone() throws Exception {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.reply("ok")
			.promptDelay(Duration.ofSeconds(2))
			.sessionOperations("close")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {
			AcpHarnessClient.AcpHarnessStream stream = client.prompt("hi").stream();
			java.util.concurrent.CompletableFuture<Void> first = new java.util.concurrent.CompletableFuture<>();
			stream.events().subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()).subscribe(event -> {
			}, first::completeExceptionally, () -> first.complete(null));
			Awaits.until(() -> agent.prompts() == 1, LIMIT);

			java.util.concurrent.atomic.AtomicReference<Throwable> secondFailure = new java.util.concurrent.atomic.AtomicReference<>();
			Thread second = new Thread(() -> {
				Thread.currentThread().interrupt();
				try {
					stream.events().blockLast();
				}
				catch (RuntimeException ex) {
					secondFailure.set(ex);
				}
			});
			second.start();
			second.join();

			assertThat(secondFailure.get()).isNotNull();
			Awaits.until(() -> agent.newSessions().size() == 2, LIMIT);
			Awaits.until(() -> agent.methods().contains("session/close"), LIMIT);
			assertThat(first).isNotDone();
			assertThat(client.sessions().open()).hasSize(1);
			first.get(10, java.util.concurrent.TimeUnit.SECONDS);
		}
	}

	/**
	 * A server answering many users passes zero, so that a second turn on a busy session
	 * fails at once instead of holding a thread for as long as the first one runs.
	 */
	@Test
	void aBusySessionFailsAtOnceForACallerThatWillNotWait() throws Exception {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("ok").promptDelay(Duration.ofSeconds(2)).build();
				AcpHarnessClient client = connect(agent, settings().build())) {
			assertBusySessionFailsAtOnce(agent, client);
		}
	}

	@Test
	void aBusySessionFailsAtOnceThroughThePool() throws Exception {
		AcpHarnessSettings settings = settings().build();
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("ok").promptDelay(Duration.ofSeconds(2)).build();
				AcpHarnessClient pool = new AcpHarnessClientPool("scripted", settings,
						() -> connect(agent, settings))) {
			assertBusySessionFailsAtOnce(agent, pool);
		}
	}

	@Test
	void aNegativeWaitIsRefused() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, settings().build())) {
			assertThatThrownBy(() -> client.prompt().waitIfBusy(Duration.ofSeconds(-1)))
				.isInstanceOf(IllegalArgumentException.class);
		}
	}

	/**
	 * Without this, a caller that starts the next turn as soon as it hears this one ended
	 * races the turn's cleanup, which runs after the caller's onComplete: harmless while
	 * every caller waited for a busy session, a spurious failure for one that does not.
	 * The sleep is for the negative half: the first turn's cleanup runs on the thread
	 * that delivered its completion, right after this test saw it, and must not release
	 * the turn the test began in the meantime.
	 */
	@Test
	void aSessionIsFreeBeforeItsCallerHearsTheTurnEnded() throws Exception {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("ok").build();
				AcpHarnessClient client = connect(agent, settings().build())) {
			java.util.concurrent.atomic.AtomicBoolean freeOnCompletion = new java.util.concurrent.atomic.AtomicBoolean();

			client.prompt().session("shared").user("one").stream().events().doOnComplete(() -> {
				try {
					freeOnCompletion
						.set(((DefaultAcpHarnessSession) client.session("shared")).tryBeginTurn(Duration.ZERO));
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
			}).blockLast(LIMIT);

			assertThat(freeOnCompletion).isTrue();
			AcpHarnessSession session = client.session("shared");
			Thread.sleep(200);
			assertThat(((DefaultAcpHarnessSession) session).tryBeginTurn(Duration.ZERO)).isFalse();
			((DefaultAcpHarnessSession) session).endTurn();
		}
	}

	@Test
	void aNamedSessionIsOpenedOnceAndReusedAcrossTurns() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, settings().build())) {

			client.prompt().session("reused").user("one").call();
			client.prompt().session("reused").user("two").call();

			assertThat(agent.newSessions()).hasSize(1);
			assertThat(agent.prompts()).isEqualTo(2);
		}
	}

	@Test
	void anEphemeralSessionIsClosedWhenItsTurnEnds() {
		// session/close is gated by sessionCapabilities.close, which acp-core enforces.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().sessionOperations("close").build();
				AcpHarnessClient client = connect(agent, settings().build())) {

			client.prompt("hi").call();

			Awaits.until(() -> agent.methods().contains("session/close"), LIMIT);
		}
	}

	@Test
	void anEphemeralTurnDoesNotWaitOnItsOwnCleanup() {
		// A turn's teardown runs on the thread that delivers the agent's replies, so
		// waiting there for
		// a session/close acknowledgement deadlocks until the timeout expires. Nothing
		// fails when it
		// does, which is why this is asserted on the clock: three scripted turns take
		// milliseconds, and
		// the bug made each of them take five seconds.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, settings().build())) {

			org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(4), () -> {
				client.prompt("one").call();
				client.prompt("two").call();
				client.prompt("three").call();
			});
		}
	}

}
