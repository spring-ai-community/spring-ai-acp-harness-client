package org.springaicommunity.acp.harness.session;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionRegistryTests {

	private final SessionRegistry registry = new SessionRegistry();

	@Test
	void createsASessionOnceAndReusesItAfterwards() {
		AtomicInteger created = new AtomicInteger();
		registry.resolve("review", name -> "sid-" + created.incrementAndGet());
		DefaultAcpHarnessSession second = registry.resolve("review", name -> "sid-" + created.incrementAndGet());

		assertThat(created).hasValue(1);
		assertThat(second.sessionId()).isEqualTo("sid-1");
	}

	@Test
	void rejectsNamesThatWouldNotBeSafeAsAFilenameOrConfigKey() {
		assertThatThrownBy(() -> registry.resolve("../escape", name -> "sid"))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> registry.resolve("", name -> "sid")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> registry.resolve("a".repeat(129), name -> "sid"))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void concurrentResolversOfTheSameNameShareOneSession() throws Exception {
		int threads = 16;
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(threads);
		AtomicInteger created = new AtomicInteger();

		for (int i = 0; i < threads; i++) {
			Thread.ofVirtual().start(() -> {
				try {
					start.await();
					registry.resolve("shared", name -> "sid-" + created.incrementAndGet());
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				finally {
					done.countDown();
				}
			});
		}
		start.countDown();
		assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();

		assertThat(created).hasValue(1);
		assertThat(registry.size()).isEqualTo(1);
	}

	/**
	 * Opening waits for the agent, for as long as the client's timeout. No other session
	 * may wait with it, whatever its name hashes to.
	 */
	@Test
	void openingOneSessionHoldsUpNoOther() throws Exception {
		CountDownLatch opening = new CountDownLatch(1);
		CountDownLatch answered = new CountDownLatch(1);
		Thread slow = Thread.ofVirtual().start(() -> registry.resolve("slow", name -> {
			opening.countDown();
			try {
				answered.await();
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return "sid-slow";
		}));
		opening.await();

		CompletableFuture<Void> others = CompletableFuture.runAsync(() -> {
			for (int i = 0; i < 1000; i++) {
				String other = "other-" + i;
				registry.resolve(other, name -> "sid");
				registry.remove(other);
			}
		});

		assertThat(others).succeedsWithin(Duration.ofSeconds(5));
		answered.countDown();
		slow.join();
		assertThat(registry.find("slow")).isNotNull();
	}

	@Test
	void aNameWhoseFirstOpenFailedIsOpenedByTheNextCaller() {
		assertThatThrownBy(() -> registry.resolve("retried", name -> {
			throw new IllegalStateException("agent said no");
		})).hasMessage("agent said no");

		assertThat(registry.resolve("retried", name -> "sid-2").sessionId()).isEqualTo("sid-2");
	}

	@Test
	void evictsIdleSessionsButNotOnesMidTurn() throws Exception {
		DefaultAcpHarnessSession idle = registry.resolve("idle", name -> "sid-idle");
		DefaultAcpHarnessSession busy = registry.resolve("busy", name -> "sid-busy");
		assertThat(busy.tryBeginTurn(Duration.ofSeconds(1))).isTrue();

		List<DefaultAcpHarnessSession> evicted = registry.evictIdle(Duration.ZERO);

		assertThat(evicted).containsExactly(idle);
		assertThat(registry.knows("busy")).isTrue();
	}

	@Test
	void aTurnPermitAdmitsOneCallerAtATime() throws Exception {
		DefaultAcpHarnessSession session = registry.resolve("one", name -> "sid");

		assertThat(session.tryBeginTurn(Duration.ofMillis(50))).isTrue();
		assertThat(session.tryBeginTurn(Duration.ofMillis(50))).isFalse();

		session.endTurn();
		assertThat(session.tryBeginTurn(Duration.ofMillis(50))).isTrue();
	}

	@Test
	void endingATurnTwiceDoesNotHandOutTwoPermits() throws Exception {
		DefaultAcpHarnessSession session = registry.resolve("one", name -> "sid");
		assertThat(session.tryBeginTurn(Duration.ofMillis(50))).isTrue();

		session.endTurn();
		session.endTurn();

		assertThat(session.tryBeginTurn(Duration.ofMillis(50))).isTrue();
		assertThat(session.tryBeginTurn(Duration.ofMillis(50))).isFalse();
	}

	/**
	 * The counterpart to {@code resolve}'s idempotence, and the reason both exist:
	 * continuing a conversation must never create a second one, and binding a name to a
	 * session the agent already has must never quietly displace whatever that name meant
	 * before.
	 */
	@Test
	void adoptingAnOpenNameIsRefusedRatherThanSilentlyRebinding() {
		registry.adopt("review", "sid-1");

		assertThatThrownBy(() -> registry.adopt("review", "sid-2")).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("sid-1")
			.hasMessageContaining("sid-2");

		assertThat(registry.find("review")).isNotNull()
			.extracting(DefaultAcpHarnessSession::sessionId)
			.isEqualTo("sid-1");
	}

	@Test
	void adoptingValidatesTheName() {
		assertThatThrownBy(() -> registry.adopt("../escape", "sid-1")).isInstanceOf(IllegalArgumentException.class);
	}

	// --- principals and release
	// -----------------------------------------------------------------

	private static SessionRegistry.Opened opened(String sessionId, AtomicInteger released) {
		return new SessionRegistry.Opened(sessionId, released::incrementAndGet);
	}

	@Test
	void aNameOpenForOnePrincipalIsRefusedToAnother() {
		SessionPrincipal alice = SessionPrincipal.of("alice");
		AtomicInteger created = new AtomicInteger();
		registry.resolve("ticket-42", alice, name -> opened("sid-" + created.incrementAndGet(), new AtomicInteger()));

		assertThatThrownBy(() -> registry.resolve("ticket-42", SessionPrincipal.of("bob"),
				name -> opened("sid-" + created.incrementAndGet(), new AtomicInteger())))
			.isInstanceOf(SessionOwnershipException.class)
			.hasMessageNotContaining("alice")
			.hasMessageNotContaining("bob");
		assertThatThrownBy(() -> registry.resolve("ticket-42", name -> "sid-" + created.incrementAndGet()))
			.isInstanceOf(SessionOwnershipException.class);
		assertThat(
				registry.resolve("ticket-42", SessionPrincipal.of("alice"), name -> opened("unused", null)).sessionId())
			.isEqualTo("sid-1");
		assertThat(created).hasValue(1);
	}

	@Test
	void removingASessionReleasesWhatItHeldExactlyOnce() {
		AtomicInteger released = new AtomicInteger();
		registry.resolve("removed", null, name -> opened("sid-1", released));

		registry.remove("removed");
		registry.remove("removed");

		assertThat(released).hasValue(1);
	}

	@Test
	void evictionAndClearingReleaseToo() {
		AtomicInteger evicted = new AtomicInteger();
		AtomicInteger cleared = new AtomicInteger();
		registry.resolve("evicted", null, name -> opened("sid-1", evicted));

		registry.evictIdle(Duration.ofMillis(-1));
		registry.resolve("cleared", null, name -> opened("sid-2", cleared));
		registry.clear();
		registry.clear();

		assertThat(evicted).hasValue(1);
		assertThat(cleared).hasValue(1);
	}

	@Test
	void adoptingATakenNameReleasesWhatTheRefusedSessionWouldHaveHeld() {
		AtomicInteger released = new AtomicInteger();
		registry.adopt("taken", "sid-1");

		assertThatThrownBy(() -> registry.adopt("taken", "sid-2", null, released::incrementAndGet))
			.isInstanceOf(IllegalStateException.class);
		assertThat(released).hasValue(1);
	}

	@Test
	void aPrincipalNeverAppearsInItsOwnToString() {
		assertThat(SessionPrincipal.of("alice@example.com").toString()).doesNotContain("alice");
	}

}
