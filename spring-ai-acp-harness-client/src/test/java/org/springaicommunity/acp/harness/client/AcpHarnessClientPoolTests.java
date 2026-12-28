package org.springaicommunity.acp.harness.client;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.acp.harness.AcpHarnessClientException;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.PoolSettings;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.mcp.McpScope;
import org.springaicommunity.acp.harness.protocol.SessionOperation;
import org.springaicommunity.acp.harness.session.AcpHarnessSession;
import org.springaicommunity.acp.harness.session.AcpHarnessSessions;
import org.springaicommunity.acp.harness.session.SessionPrincipal;
import org.springaicommunity.acp.harness.session.SessionRegistry;
import org.springaicommunity.acp.harness.session.StoredSession;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Routing, stickiness and replacement, against a fake connection rather than an agent.
 *
 * <p>
 * Nothing here needs a real agent: what the pool decides is which connection a name goes
 * to and when a connection is replaced, and a fake makes both observable in a way a
 * subprocess would not.
 */
class AcpHarnessClientPoolTests {

	@TempDir
	Path workspace;

	private final AtomicInteger connections = new AtomicInteger();

	private final List<FakeClient> created = new ArrayList<>();

	private AcpHarnessSettings settings(int processes, int sessionsPerProcess) {
		return AcpHarnessSettings.builder("fake", workspace)
			.pool(new PoolSettings(processes, sessionsPerProcess, PoolSettings.DEFAULT_MAX_RESTARTS))
			.build();
	}

	private AcpHarnessClientPool pool(AcpHarnessSettings settings) {
		return new AcpHarnessClientPool("fake", settings, this::newClient);
	}

	private static final SessionPrincipal ALICE = SessionPrincipal.of("alice");

	private static final SessionPrincipal BOB = SessionPrincipal.of("bob");

	/**
	 * A pool over a runtime whose MCP servers are shared by every session in a process.
	 */
	private AcpHarnessClientPool processScoped(AcpHarnessSettings settings) {
		return new AcpHarnessClientPool("fake", settings, this::newClient, McpScope.PROCESS);
	}

	private AcpHarnessClient newClient() {
		FakeClient client = new FakeClient(connections.incrementAndGet());
		created.add(client);
		return client;
	}

	@Test
	@DisplayName("a session's out-of-turn events come from the process it is open in")
	void listensOnTheProcessTheSessionIsOpenIn() {
		try (AcpHarnessClientPool pool = pool(settings(2, 1))) {
			pool.openSession("a");
			pool.openSession("b");

			assertThat(pool.unprompted("b").blockFirst())
				.isEqualTo(new org.springaicommunity.acp.harness.event.AcpHarnessEvent.Text("process 2: b"));
			assertThatThrownBy(() -> pool.unprompted("never-opened")).isInstanceOf(IllegalStateException.class);
		}
	}

	@Test
	@DisplayName("nothing is connected until something is asked of the pool")
	void connectsLazily() {
		try (AcpHarnessClientPool pool = pool(settings(2, 32))) {
			assertThat(pool.openConnections()).isZero();

			pool.openSession("a");

			assertThat(pool.openConnections()).isEqualTo(1);
		}
	}

	@Test
	@DisplayName("a named session always goes back to the connection that has its context")
	void namedSessionsAreSticky() {
		try (AcpHarnessClientPool pool = pool(settings(3, 32))) {
			pool.openSession("review");
			FakeClient owner = created.get(0);

			for (int i = 0; i < 5; i++) {
				pool.prompt().session("review").user("again").call();
			}

			assertThat(owner.prompts).isEqualTo(5);
			assertThat(created).hasSize(1);
		}
	}

	@Test
	@DisplayName("unrelated conversations spread across the pool")
	void spreadsAcrossConnections() {
		try (AcpHarnessClientPool pool = pool(settings(3, 32))) {
			pool.openSession("a");
			pool.openSession("b");
			pool.openSession("c");

			assertThat(pool.openConnections()).isEqualTo(3);
			assertThat(created).allSatisfy(client -> assertThat(client.registry.size()).isEqualTo(1));
		}
	}

	@Test
	@DisplayName("a full pool says so, and says what to change")
	void refusesWhenFull() {
		try (AcpHarnessClientPool pool = pool(settings(2, 1))) {
			pool.openSession("a");
			pool.openSession("b");

			assertThatThrownBy(() -> pool.openSession("c")).isInstanceOf(AcpHarnessClientException.class)
				.hasMessageContaining("maximum of 2 sessions")
				.hasMessageContaining("spring.ai.acp.harness.pool");
		}
	}

	@Test
	@DisplayName("a connection that reports itself dead is replaced on next use")
	void replacesADeadConnection() {
		try (AcpHarnessClientPool pool = pool(settings(1, 32))) {
			pool.openSession("a");
			FakeClient first = created.get(0);
			first.alive.set(false);

			pool.openSession("b");

			assertThat(created).hasSize(2);
			assertThat(first.closed).isTrue();
		}
	}

	@Test
	@DisplayName("a connection that keeps dying is left down rather than respawned forever")
	void stopsReplacingAfterTheBudget() {
		AcpHarnessSettings settings = AcpHarnessSettings.builder("fake", workspace)
			.pool(new PoolSettings(1, 32, 2))
			.build();
		try (AcpHarnessClientPool pool = new AcpHarnessClientPool("fake", settings, () -> {
			FakeClient client = (FakeClient) newClient();
			client.alive.set(false);
			return client;
		})) {
			assertThatThrownBy(() -> {
				for (int i = 0; i < 10; i++) {
					pool.openSession("s" + i);
				}
			}).isInstanceOf(AcpHarnessClientException.class);
			assertThat(created).hasSizeLessThanOrEqualTo(4);
		}
	}

	@Test
	@DisplayName("sweeping evicts idle sessions and gives their place in the pool back")
	void sweepFreesCapacity() {
		try (AcpHarnessClientPool pool = pool(settings(1, 1))) {
			pool.openSession("a");
			created.get(0).registry.clear();

			// The name was holding the only place in the pool; the sweep should notice it
			// is gone.
			pool.openSession("b");

			assertThat(created).hasSize(1);
		}
	}

	@Test
	@DisplayName("closing a session frees its name and tells the connection that owns it")
	void closeReleasesTheName() {
		try (AcpHarnessClientPool pool = pool(settings(1, 32))) {
			pool.openSession("a");

			pool.sessions().close("a");

			assertThat(pool.session("a")).isNull();
			assertThat(created.get(0).registry.knows("a")).isFalse();
		}
	}

	@Test
	@DisplayName("closing the pool closes every connection it opened")
	void closeClosesEverything() {
		AcpHarnessClientPool pool = pool(settings(2, 32));
		pool.openSession("a");
		pool.openSession("b");

		pool.close();

		assertThat(created).allSatisfy(client -> assertThat(client.closed).isTrue());
		assertThat(pool.openConnections()).isZero();
	}

	@Test
	@DisplayName("a connection still being built when the pool closes is closed, not left running")
	void closeDoesNotOrphanAConnectionBeingBuilt() throws Exception {
		CountDownLatch connecting = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		AcpHarnessClientPool pool = new AcpHarnessClientPool("fake", settings(1, 32), () -> {
			connecting.countDown();
			awaitQuietly(finish);
			return newClient();
		});
		ExecutorService caller = Executors.newSingleThreadExecutor();
		try {
			Future<AcpHarnessSession> opening = caller.submit(() -> pool.openSession("a"));
			assertThat(connecting.await(5, TimeUnit.SECONDS)).isTrue();

			pool.close();
			finish.countDown();

			assertThatThrownBy(() -> opening.get(5, TimeUnit.SECONDS))
				.hasCauseInstanceOf(AcpHarnessClientException.class);
			assertThat(created).hasSize(1);
			assertThat(created.get(0).closed).isTrue();
			assertThat(pool.openConnections()).isZero();
		}
		finally {
			finish.countDown();
			caller.shutdownNow();
		}
	}

	@Test
	@DisplayName("a closed pool refuses work instead of starting an agent nobody will close")
	void aClosedPoolStartsNothing() {
		AcpHarnessClientPool pool = pool(settings(2, 32));
		pool.close();

		assertThatThrownBy(() -> pool.openSession("a")).isInstanceOf(AcpHarnessClientException.class)
			.hasMessageContaining("closed");
		assertThatThrownBy(() -> pool.prompt().user("hi").call()).isInstanceOf(AcpHarnessClientException.class)
			.hasMessageContaining("closed");

		assertThat(created).isEmpty();
	}

	@Test
	@DisplayName("a closed pool says it is closed, even when every connection has used up its restarts")
	void aClosedPoolSaysSoBeforeAnythingElse() {
		AcpHarnessClientPool pool = pool(settings(1, 32));
		for (int i = 0; i < 20 && pool.isAlive(); i++) {
			try {
				pool.openSession("a" + i);
				created.get(created.size() - 1).alive.set(false);
			}
			catch (AcpHarnessClientException ex) {
				// Expected once the restart budget runs out.
			}
		}
		assertThat(pool.isAlive()).isFalse();
		pool.close();

		assertThatThrownBy(() -> pool.openSession("b")).isInstanceOf(AcpHarnessClientException.class)
			.hasMessageContaining("closed");
		assertThatThrownBy(() -> pool.prompt().user("hi").call()).isInstanceOf(AcpHarnessClientException.class)
			.hasMessageContaining("closed");
		assertThatThrownBy(() -> pool.sessions().list()).isInstanceOf(AcpHarnessClientException.class)
			.hasMessageContaining("closed");
	}

	private static void awaitQuietly(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	@Test
	@DisplayName("a throwaway turn runs without taking a name")
	void ephemeralTurns() {
		try (AcpHarnessClientPool pool = pool(settings(1, 32))) {
			String answer = pool.prompt("hello").call().content();

			assertThat(answer).isEqualTo("ok");
			assertThat(created.get(0).lastSessionName).isNull();
		}
	}

	@Test
	@DisplayName("a streamed turn picks its connection on subscription, not when it was described")
	void streamsAreDeferred() {
		try (AcpHarnessClientPool pool = pool(settings(1, 32))) {
			AcpHarnessClient.AcpHarnessStream stream = pool.prompt("hello").stream();
			assertThat(pool.openConnections()).isZero();

			List<AcpHarnessEvent> events = stream.events().collectList().block();

			assertThat(events).hasSize(2);
			assertThat(pool.openConnections()).isEqualTo(1);
		}
	}

	@Test
	@DisplayName("process-scoped MCP: two principals never share a process")
	void processScopedPrincipalsNeverShare() {
		try (AcpHarnessClientPool pool = processScoped(settings(2, 32))) {
			pool.openSession("a", ALICE);
			pool.openSession("b", BOB);
			pool.openSession("c", ALICE);

			assertThat(created).hasSize(2);
			assertThat(created.get(0).registry.knows("a")).isTrue();
			assertThat(created.get(0).registry.knows("c")).isTrue();
			assertThat(created.get(1).registry.knows("b")).isTrue();
		}
	}

	@Test
	@DisplayName("process-scoped MCP: one principal's sessions share a process")
	void processScopedPrincipalShares() {
		try (AcpHarnessClientPool pool = processScoped(settings(3, 32))) {
			pool.openSession("a", ALICE);
			pool.openSession("b", ALICE);
			pool.openSession("c", ALICE);

			assertThat(created).hasSize(1);
		}
	}

	@Test
	@DisplayName("process-scoped MCP: a principal with no process free is refused, naming max-processes")
	void processScopedRefusesWhenEveryProcessServesSomeoneElse() {
		try (AcpHarnessClientPool pool = processScoped(settings(1, 32))) {
			pool.openSession("a", ALICE);

			assertThatThrownBy(() -> pool.openSession("b", BOB)).isInstanceOf(AcpHarnessClientException.class)
				.hasMessageContaining("spring.ai.acp.harness.pool.max-processes");
			assertThat(created.get(0).registry.knows("b")).isFalse();
		}
	}

	@Test
	@DisplayName("process-scoped MCP: an idle process is restarted before it serves someone else")
	void processScopedRecyclesOnHandover() {
		try (AcpHarnessClientPool pool = processScoped(settings(1, 32))) {
			pool.openSession("a", ALICE);
			pool.sessions().close("a");

			pool.openSession("b", BOB);

			assertThat(created).hasSize(2);
			assertThat(created.get(0).closed).isTrue();
			assertThat(created.get(1).registry.knows("b")).isTrue();
		}
	}

	@Test
	@DisplayName("process-scoped MCP: an idle process goes back to the same principal without a restart")
	void processScopedKeepsTheProcessForItsOwner() {
		try (AcpHarnessClientPool pool = processScoped(settings(1, 32))) {
			pool.openSession("a", ALICE);
			pool.sessions().close("a");

			pool.openSession("b", ALICE);

			assertThat(created).hasSize(1);
		}
	}

	@Test
	@DisplayName("process-scoped MCP: handing a process over does not spend the restart budget")
	void processScopedHandoverIsNotARestart() {
		AcpHarnessSettings settings = AcpHarnessSettings.builder("fake", workspace)
			.pool(new PoolSettings(1, 32, 1))
			.build();
		try (AcpHarnessClientPool pool = processScoped(settings)) {
			for (int i = 0; i < 4; i++) {
				String name = "s" + i;
				pool.openSession(name, i % 2 == 0 ? ALICE : BOB);
				pool.sessions().close(name);
			}

			assertThat(created).hasSize(4);
			assertThat(pool.isAlive()).isTrue();
		}
	}

	@Test
	@DisplayName("process-scoped MCP: an unnamed turn holds its process until it ends")
	void processScopedEphemeralTurnHoldsItsProcess() {
		try (AcpHarnessClientPool pool = processScoped(settings(1, 32))) {
			BaseSubscriber<AcpHarnessEvent> firstEventOnly = new BaseSubscriber<>() {
				@Override
				protected void hookOnSubscribe(org.reactivestreams.Subscription subscription) {
					request(1);
				}
			};
			pool.prompt().principal(ALICE).user("hello").stream().events().subscribe(firstEventOnly);

			assertThatThrownBy(() -> pool.openSession("b", BOB)).isInstanceOf(AcpHarnessClientException.class);

			firstEventOnly.cancel();
			pool.openSession("b", BOB);

			assertThat(created).hasSize(2);
		}
	}

	@Test
	@DisplayName("session-scoped MCP: principals are placed by load alone, as before")
	void sessionScopedIgnoresPrincipals() {
		try (AcpHarnessClientPool pool = pool(settings(1, 32))) {
			pool.openSession("a", ALICE);
			pool.openSession("b", BOB);

			assertThat(created).hasSize(1);
		}
	}

	@Test
	@DisplayName("a fork opens on the process its source is in, even when another is idle")
	void forksOnTheSourcesProcess() {
		try (AcpHarnessClientPool pool = pool(settings(2, 32))) {
			pool.openSession("a");
			pool.openSession("b");
			pool.openSession("c");
			pool.sessions().close("b");

			AcpHarnessSession fork = pool.sessions().fork("a", "question");
			pool.prompt().session("question").user("why?").call();

			assertThat(fork.sessionId()).isEqualTo("fork-1-question");
			assertThat(created.get(0).lastSessionName).isEqualTo("question");
			assertThat(created.get(0).prompts).isEqualTo(1);
		}
	}

	@Test
	@DisplayName("deleting an open session goes to its process and frees its name")
	void deletesOnTheOwningProcess() {
		try (AcpHarnessClientPool pool = pool(settings(2, 32))) {
			pool.openSession("a");
			pool.openSession("b");
			AcpHarnessSession fork = pool.sessions().fork("b", "question");

			pool.sessions().delete(fork.sessionId());

			assertThat(created.get(0).deleted).isEmpty();
			assertThat(created.get(1).deleted).containsExactly(fork.sessionId());
			assertThat(pool.session("question")).isNull();
			assertThat(pool.sessions().fork("a", "question").sessionId()).isEqualTo("fork-1-question");
		}
	}

	@Test
	@DisplayName("a fork is refused when its source's process is full, whatever room the others have")
	void refusesToForkOnAFullProcess() {
		try (AcpHarnessClientPool pool = pool(settings(2, 1))) {
			pool.openSession("a");

			assertThatThrownBy(() -> pool.sessions().fork("a", "question"))
				.isInstanceOf(AcpHarnessCapacityException.class)
				.hasMessageContaining("max-sessions-per-process");
		}
	}

	@Test
	@DisplayName("a fork needs an open source and a free name, and a failed one leaves the name free")
	void forkLeavesNoNameBehind() {
		try (AcpHarnessClientPool pool = pool(settings(2, 32))) {
			pool.openSession("a");
			pool.openSession("b");

			assertThatThrownBy(() -> pool.sessions().fork("missing", "question"))
				.isInstanceOf(IllegalStateException.class);
			assertThatThrownBy(() -> pool.sessions().fork("a", "b")).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("already open");

			created.get(0).forksFail = true;
			assertThatThrownBy(() -> pool.sessions().fork("a", "question")).hasMessage("the agent refused");
			assertThat(pool.sessions().fork("b", "question").sessionId()).isEqualTo("fork-2-question");
		}
	}

	@Test
	@DisplayName("under process scope, a deleted fork no longer keeps its process from another principal")
	void processScopedForkIsReleasedByItsDelete() {
		try (AcpHarnessClientPool pool = processScoped(settings(1, 32))) {
			pool.openSession("a", ALICE);
			AcpHarnessSession fork = pool.sessions().fork("a", "question", ALICE);
			pool.sessions().delete(fork.sessionId());
			pool.sessions().close("a");

			assertThat(pool.openSession("b", BOB)).isNotNull();
		}
	}

	/**
	 * Making room waits for the agent to close what is idle. Only the caller who needs
	 * the room may wait with it.
	 */
	@Test
	@DisplayName("a full pool making room does not hold up sessions that already have a place")
	void makingRoomHoldsUpNobodyElse() throws Exception {
		CountDownLatch evicting = new CountDownLatch(1);
		CountDownLatch evicted = new CountDownLatch(1);
		ExecutorService callers = Executors.newFixedThreadPool(2);
		try (AcpHarnessClientPool pool = pool(settings(1, 2))) {
			pool.openSession("a");
			pool.openSession("b");
			FakeClient full = created.get(0);
			full.onEvict = () -> {
				evicting.countDown();
				awaitQuietly(evicted);
				full.registry.remove("a");
			};

			Future<AcpHarnessSession> waiting = callers.submit(() -> pool.openSession("c"));
			assertThat(evicting.await(5, TimeUnit.SECONDS)).isTrue();
			Future<?> others = callers.submit(() -> {
				pool.prompt().session("b").user("again").call();
				pool.sessions().fork("missing", "x");
			});

			assertThatThrownBy(() -> others.get(5, TimeUnit.SECONDS)).hasMessageContaining("'missing' is not open");
			evicted.countDown();
			assertThat(waiting.get(5, TimeUnit.SECONDS).name()).isEqualTo("c");
		}
		finally {
			evicted.countDown();
			callers.shutdownNow();
		}
	}

	/** An {@link AcpHarnessClient} that records what was asked of it and nothing else. */
	private static final class FakeClient implements AcpHarnessClient {

		private final int index;

		private final SessionRegistry registry = new SessionRegistry();

		private final AtomicBoolean alive = new AtomicBoolean(true);

		private int prompts;

		private String lastSessionName;

		private boolean closed;

		private boolean forksFail;

		private Runnable onEvict = () -> {
		};

		private final List<String> deleted = new ArrayList<>();

		private FakeClient(int index) {
			this.index = index;
		}

		@Override
		public PromptSpec prompt() {
			return new FakePromptSpec();
		}

		@Override
		public reactor.core.publisher.Flux<org.springaicommunity.acp.harness.event.AcpHarnessEvent> unprompted(
				String name, SessionPrincipal principal) {
			return reactor.core.publisher.Flux.just(
					new org.springaicommunity.acp.harness.event.AcpHarnessEvent.Text("process " + index + ": " + name));
		}

		@Override
		public void evictIdleSessions() {
			onEvict.run();
		}

		@Override
		public String runtimeId() {
			return "fake";
		}

		@Override
		public AcpHarnessInfo harnessInfo() {
			return new AcpHarnessInfo("fake", "1." + index);
		}

		@Override
		public boolean isAlive() {
			return alive.get();
		}

		@Override
		public AcpHarnessSessions sessions() {
			return new FakeSessions();
		}

		@Override
		public @Nullable AcpHarnessSession session(String name) {
			return registry.find(name);
		}

		@Override
		public AcpHarnessSession openSession(String name) {
			return registry.resolve(name, n -> "sid-" + index + "-" + n);
		}

		@Override
		public AcpHarnessSession openSession(String name, @Nullable SessionPrincipal principal) {
			return registry.resolve(name, principal, n -> new SessionRegistry.Opened("sid-" + index + "-" + n, () -> {
			}));
		}

		@Override
		public void close() {
			closed = true;
		}

		private final class FakePromptSpec implements PromptSpec {

			private String sessionName;

			@Override
			public PromptSpec session(String name) {
				this.sessionName = name;
				return this;
			}

			@Override
			public PromptSpec principal(@Nullable SessionPrincipal principal) {
				return this;
			}

			@Override
			public PromptSpec user(String text) {
				return this;
			}

			@Override
			public PromptSpec options(@Nullable AcpHarnessOptions options) {
				return this;
			}

			@Override
			public PromptSpec options(java.util.function.Consumer<AcpHarnessOptions.Builder> customizer) {
				return this;
			}

			@Override
			public AcpHarnessResponse call() {
				run();
				return new AcpHarnessResponse() {

					@Override
					public String content() {
						return "ok";
					}

					@Override
					public AcpHarnessEvent.Completed completion() {
						return new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN);
					}
				};
			}

			@Override
			public AcpHarnessStream stream() {
				return () -> Flux.defer(() -> {
					run();
					return Flux.just(new AcpHarnessEvent.Text("ok"),
							new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
				});
			}

			private void run() {
				prompts++;
				lastSessionName = sessionName;
				if (sessionName != null) {
					openSession(sessionName);
				}
			}

		}

		private final class FakeSessions implements AcpHarnessSessions {

			@Override
			public List<StoredSession> list() {
				return List.of();
			}

			@Override
			public List<StoredSession> list(Path cwd) {
				return List.of();
			}

			@Override
			public AcpHarnessSession load(String name, String sessionId) {
				return registry.adopt(name, sessionId);
			}

			@Override
			public AcpHarnessSession resume(String name, String sessionId) {
				return registry.adopt(name, sessionId);
			}

			@Override
			public AcpHarnessSession fork(String source, String name, @Nullable SessionPrincipal principal,
					AcpHarnessOptions options) {
				if (forksFail) {
					throw new IllegalStateException("the agent refused");
				}
				return registry.adopt(name, "fork-" + index + "-" + name, principal, null);
			}

			@Override
			public void delete(String sessionId) {
				deleted.add(sessionId);
				registry.all()
					.stream()
					.filter(session -> session.sessionId().equals(sessionId))
					.forEach(session -> registry.remove(session.name()));
			}

			@Override
			public void close(String name) {
				registry.remove(name);
			}

			@Override
			public List<AcpHarnessSession> open() {
				return List.copyOf(registry.all());
			}

			@Override
			public @Nullable AcpHarnessSession find(String name) {
				return registry.find(name);
			}

			@Override
			public boolean supports(SessionOperation operation) {
				return true;
			}

		}

	}

	/**
	 * The regression that made the re-assertion in {@code clientFor} necessary: replacing
	 * a dead connection releases the names it held, and a name released and not re-taken
	 * lands on a different connection next time — the same conversation, on two
	 * processes, under one name.
	 */
	@Test
	@DisplayName("a session keeps its connection after that connection has been replaced")
	void stickinessSurvivesAReplacement() {
		try (AcpHarnessClientPool pool = pool(settings(3, 32))) {
			pool.openSession("review");
			created.get(0).alive.set(false);

			pool.openSession("review");
			pool.openSession("review");

			// One replacement, and nothing beyond it: the name went back to where it
			// landed.
			assertThat(created).hasSize(2);
			assertThat(created.get(1).registry.knows("review")).isTrue();
		}
	}

	@Test
	@DisplayName("asking who the agent is does not start one")
	void harnessInfoDoesNotConnect() {
		try (AcpHarnessClientPool pool = pool(settings(1, 32))) {
			assertThat(pool.harnessInfo()).isNull();
			assertThat(pool.openConnections()).isZero();

			pool.openSession("a");

			assertThat(pool.harnessInfo()).isNotNull();
		}
	}

	/**
	 * The name is only let go after it has been missing across two sweeps, so a sweep
	 * landing between assigning a name and opening its session cannot send the next call
	 * elsewhere.
	 */
	@Test
	@DisplayName("a name is not forgotten by the first sweep that finds its session missing")
	void pruningTakesTwoSweeps() {
		try (AcpHarnessClientPool pool = pool(settings(2, 32))) {
			pool.openSession("review");
			FakeClient owner = created.get(0);
			owner.registry.clear();

			pool.evictIdleSessions();
			pool.openSession("review");

			assertThat(created).hasSize(1);
			assertThat(owner.registry.knows("review")).isTrue();
		}
	}

	@Test
	@DisplayName("a name whose session is gone for two sweeps is let go")
	void pruningHappensEventually() {
		try (AcpHarnessClientPool pool = pool(settings(2, 32))) {
			pool.openSession("review");
			created.get(0).registry.clear();

			pool.evictIdleSessions();
			pool.evictIdleSessions();

			assertThat(pool.session("review")).isNull();
		}
	}

}
