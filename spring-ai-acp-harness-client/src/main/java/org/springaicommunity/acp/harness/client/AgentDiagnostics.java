package org.springaicommunity.acp.harness.client;

import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.process.RecentItems;

/**
 * Keeps the agent's last few lines of stderr, so a failed handshake can say why.
 *
 * <p>
 * Worth the class. When an agent refuses to start, the reason is on its stderr and
 * nowhere else — "Configuration is invalid … Expected \"manual\" | \"auto\" |
 * \"disabled\", got false", or "Authentication required" — while the protocol failure
 * this library sees is a handshake that never completed. Logging stderr at debug and then
 * reporting only the handshake leaves an operator with a message that names the runtime
 * and nothing else, for a problem that is entirely explicable. Bounded because an agent
 * that fails noisily should not put its whole log in an exception message.
 */
final class AgentDiagnostics {

	private static final int KEPT_LINES = 10;

	/** How long to let a failing agent finish explaining itself. */
	private static final Duration SETTLE = Duration.ofMillis(500);

	/** Agents colour their errors for a terminal; an exception message is not one. */
	private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;]*[a-zA-Z]");

	private final RecentItems<String> lines = new RecentItems<>(KEPT_LINES);

	void record(@Nullable String line) {
		if (line == null) {
			return;
		}
		String plain = ANSI.matcher(line).replaceAll("").strip();
		if (!plain.isEmpty()) {
			lines.add(plain);
		}
	}

	/**
	 * The agent's complaint, waiting briefly for it to arrive.
	 *
	 * <p>
	 * The SDK drains the child's stderr on its own scheduler, so whether a line written
	 * microseconds before the process died has been dispatched by the time the handshake
	 * gives up is a race — and one that resolves the wrong way often enough to matter,
	 * since the whole point is to have the explanation when things go wrong. Waiting
	 * costs nothing here: this path has already failed and is about to throw. An agent
	 * that said nothing costs the full half second, once, on the way to an error.
	 */
	String settledSummary() {
		List<String> said = lines.awaitAny(SETTLE);
		return said.isEmpty() ? "" : "; the agent reported: " + String.join(" | ", said);
	}

}
