package org.springaicommunity.acp.harness.session;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.Validation;
import org.springaicommunity.acp.harness.protocol.SessionOperation;

import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * {@link AcpHarnessSessions} over one connected agent.
 *
 * <p>
 * Pagination is followed to the end rather than exposed, because a cursor is a protocol
 * detail and an agent with more sessions than fit in one page is not a different kind of
 * agent; the walk is bounded so a misbehaving agent that always returns a cursor cannot
 * spin forever.
 */
public final class DefaultAcpHarnessSessions implements AcpHarnessSessions {

	private static final Logger logger = LoggerFactory.getLogger(DefaultAcpHarnessSessions.class);

	/**
	 * An agent that keeps handing back a cursor is broken; stop rather than paginate
	 * forever.
	 */
	private static final int MAX_PAGES = 100;

	private final AcpAsyncClient acp;

	private final String runtimeId;

	private final AcpHarnessSettings settings;

	private final SessionRegistry registry;

	private final SessionLifecycle lifecycle;

	public DefaultAcpHarnessSessions(AcpAsyncClient acp, String runtimeId, AcpHarnessSettings settings,
			SessionRegistry registry, SessionLifecycle lifecycle) {
		this.acp = acp;
		this.runtimeId = runtimeId;
		this.settings = settings;
		this.registry = registry;
		this.lifecycle = lifecycle;
	}

	@Override
	public List<StoredSession> list() {
		return list(settings.workspace());
	}

	@Override
	public List<StoredSession> list(Path cwd) {
		require(SessionOperation.LIST);
		List<StoredSession> found = new ArrayList<>();
		String cursor = null;
		for (int page = 0; page < MAX_PAGES; page++) {
			AcpSchema.ListSessionsResponse response = acp
				.listSessions(new AcpSchema.ListSessionsRequest(cwd == null ? null : cwd.toString(), cursor, null))
				.block(settings.timeout());
			if (response == null) {
				break;
			}
			if (response.sessions() != null) {
				response.sessions()
					.stream()
					.filter(info -> info.sessionId() != null)
					.map(StoredSession::from)
					.forEach(found::add);
			}
			cursor = response.nextCursor();
			if (cursor == null || cursor.isBlank()) {
				return List.copyOf(found);
			}
		}
		logger.warn("Runtime '{}' kept returning a session/list cursor after {} pages; stopping with {} session(s)",
				runtimeId, MAX_PAGES, found.size());
		return List.copyOf(found);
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
		require(SessionOperation.LOAD);
		Validation.requireText(sessionId, "session id");
		return lifecycle.load(name, sessionId, principal);
	}

	@Override
	public AcpHarnessSession resume(String name, String sessionId, @Nullable SessionPrincipal principal) {
		require(SessionOperation.RESUME);
		Validation.requireText(sessionId, "session id");
		return lifecycle.resume(name, sessionId, principal);
	}

	@Override
	public AcpHarnessSession fork(String source, String name) {
		return fork(source, name, currentPrincipal());
	}

	@Override
	public AcpHarnessSession fork(String source, String name, @Nullable SessionPrincipal principal,
			AcpHarnessOptions options) {
		require(SessionOperation.FORK);
		DefaultAcpHarnessSession original = registry.find(source);
		if (original == null) {
			throw new IllegalStateException("Session '" + source + "' is not open, so it cannot be forked");
		}
		return lifecycle.fork(original, name, principal, settings.merge(options));
	}

	private @Nullable SessionPrincipal currentPrincipal() {
		return settings.mcp().principals().current();
	}

	@Override
	public void delete(String sessionId) {
		require(SessionOperation.DELETE);
		Validation.requireText(sessionId, "session id");
		lifecycle.delete(sessionId);
	}

	@Override
	public void close(String name) {
		lifecycle.close(name);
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
		return lifecycle.supports(operation);
	}

	private void require(SessionOperation operation) {
		if (!supports(operation)) {
			throw new UnsupportedAcpHarnessOperationException(runtimeId, operation);
		}
	}

}
