package org.springaicommunity.acp.harness.test;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.client.AcpHarnessInfo;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.protocol.SessionOperation;
import org.springaicommunity.acp.harness.session.AcpHarnessSession;
import org.springaicommunity.acp.harness.session.AcpHarnessSessions;
import org.springaicommunity.acp.harness.session.SessionRegistry;
import org.springaicommunity.acp.harness.session.StoredSession;
import org.springaicommunity.acp.harness.session.UnsupportedAcpHarnessOperationException;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Flux;

/**
 * An {@link AcpHarnessClient} with no agent behind it, for testing what an application
 * asks of one. It records the last prompt and answers every turn with the events it was
 * given, or with "ok".
 *
 * <p>
 * It opens no session and has none of the optional session operations. To test against
 * the real client, use {@link ScriptedAcpAgent}.
 */
public class FakeAcpHarnessClient implements AcpHarnessClient {

	private volatile List<AcpHarnessEvent> events = List.of(new AcpHarnessEvent.Text("ok"), completed());

	private final Set<String> openSessions = ConcurrentHashMap.newKeySet();

	private volatile @Nullable String sent;

	private volatile @Nullable String sessionName;

	private volatile AcpHarnessOptions options = AcpHarnessOptions.none();

	/** Answers every later turn with {@code text}. */
	public void reply(String text) {
		streams(new AcpHarnessEvent.Text(text), completed());
	}

	/** Answers every later turn with {@code events}. */
	public void streams(AcpHarnessEvent... events) {
		this.events = List.of(events);
	}

	/** Makes {@link #session} answer for {@code name}. */
	public void hasSession(String name) {
		openSessions.add(name);
	}

	/** What the last prompt said. */
	public @Nullable String sent() {
		return sent;
	}

	/** The session the last prompt named, or null when it named none. */
	public @Nullable String sessionName() {
		return sessionName;
	}

	/** The options of the last prompt that had any. */
	public AcpHarnessOptions options() {
		return options;
	}

	private static AcpHarnessEvent.Completed completed() {
		return new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN);
	}

	@Override
	public PromptSpec prompt() {
		return new FakePromptSpec();
	}

	@Override
	public String runtimeId() {
		return "fake";
	}

	@Override
	public @Nullable AcpHarnessInfo harnessInfo() {
		return new AcpHarnessInfo("fake", "1.0");
	}

	@Override
	public AcpHarnessSessions sessions() {
		return new NoSessions();
	}

	@Override
	public @Nullable AcpHarnessSession session(String name) {
		return openSessions.contains(name) ? new SessionRegistry().resolve(name, n -> "sid") : null;
	}

	@Override
	public AcpHarnessSession openSession(String name) {
		throw new UnsupportedOperationException("the fake client opens no sessions");
	}

	@Override
	public void close() {
	}

	private record Response(String content, AcpHarnessEvent.Completed completion) implements AcpHarnessResponse {
	}

	private final class FakePromptSpec implements PromptSpec {

		@Override
		public PromptSpec session(String name) {
			sessionName = name;
			return this;
		}

		@Override
		public PromptSpec user(String text) {
			sent = text;
			return this;
		}

		@Override
		public PromptSpec options(@Nullable AcpHarnessOptions requested) {
			options = requested == null ? AcpHarnessOptions.none() : requested;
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
			AcpHarnessEvent.Completed completion = completed();
			for (AcpHarnessEvent event : events) {
				if (event instanceof AcpHarnessEvent.Text text) {
					content.append(text.text());
				}
				else if (event instanceof AcpHarnessEvent.Completed completed) {
					completion = completed;
				}
			}
			return new Response(content.toString(), completion);
		}

		@Override
		public AcpHarnessStream stream() {
			return () -> Flux.fromIterable(events);
		}

	}

	private static final class NoSessions implements AcpHarnessSessions {

		private static UnsupportedAcpHarnessOperationException unsupported(SessionOperation operation) {
			return new UnsupportedAcpHarnessOperationException("fake", operation);
		}

		@Override
		public List<StoredSession> list() {
			throw unsupported(SessionOperation.LIST);
		}

		@Override
		public List<StoredSession> list(Path cwd) {
			throw unsupported(SessionOperation.LIST);
		}

		@Override
		public AcpHarnessSession load(String name, String sessionId) {
			throw unsupported(SessionOperation.LOAD);
		}

		@Override
		public AcpHarnessSession resume(String name, String sessionId) {
			throw unsupported(SessionOperation.RESUME);
		}

		@Override
		public void delete(String sessionId) {
			throw unsupported(SessionOperation.DELETE);
		}

		@Override
		public void close(String name) {
		}

		@Override
		public List<AcpHarnessSession> open() {
			return List.of();
		}

		@Override
		public @Nullable AcpHarnessSession find(String name) {
			return null;
		}

		@Override
		public boolean supports(SessionOperation operation) {
			return false;
		}

	}

}
