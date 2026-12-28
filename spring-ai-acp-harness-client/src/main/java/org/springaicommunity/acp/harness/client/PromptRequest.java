package org.springaicommunity.acp.harness.client;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.client.AcpHarnessClient.AcpHarnessResponse;
import org.springaicommunity.acp.harness.client.AcpHarnessClient.AcpHarnessStream;
import org.springaicommunity.acp.harness.client.AcpHarnessClient.PromptSpec;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;
import org.springaicommunity.acp.harness.session.SessionPrincipal;

/**
 * One prompt, as an application described it.
 *
 * @param sessionName the session to run in, or null for a throwaway one
 * @param principal who the turn is for, already resolved; null for nobody
 * @param busyWait how long to wait for a busy session, or null for the turn's timeout
 */
record PromptRequest(String text, @Nullable String sessionName, AcpHarnessOptions options,
		@Nullable SessionPrincipal principal, @Nullable Duration busyWait) {

	/** What runs a prompt once it is described. */
	interface Runner {

		default AcpHarnessResponse call(PromptRequest request) {
			return Objects.requireNonNull(stream(request).response().block(), "a turn has an answer or fails");
		}

		AcpHarnessStream stream(PromptRequest request);

	}

	/** Describes this prompt again, to another client. */
	PromptSpec on(AcpHarnessClient client) {
		PromptSpec spec = client.prompt().principal(principal).waitIfBusy(busyWait).user(text).options(options);
		return sessionName == null ? spec : spec.session(sessionName);
	}

	/** The {@link PromptSpec} behind every client of this library. */
	static final class Builder implements PromptSpec {

		private final Runner runner;

		private final Supplier<@Nullable SessionPrincipal> currentPrincipal;

		private final StringBuilder text = new StringBuilder();

		private @Nullable String sessionName;

		private AcpHarnessOptions options = AcpHarnessOptions.none();

		private @Nullable SessionPrincipal principal;

		private @Nullable Duration busyWait;

		/**
		 * @param currentPrincipal asked when the prompt names nobody, on the thread that
		 * calls {@link #call} or {@link #stream} and never later; see
		 * {@code SessionPrincipalResolver}
		 */
		Builder(Runner runner, Supplier<@Nullable SessionPrincipal> currentPrincipal) {
			this.runner = runner;
			this.currentPrincipal = currentPrincipal;
		}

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
			return runner.call(request());
		}

		@Override
		public AcpHarnessStream stream() {
			return runner.stream(request());
		}

		private PromptRequest request() {
			if (text.isEmpty()) {
				throw new IllegalStateException("prompt is empty; call user(...) before call() or stream()");
			}
			return new PromptRequest(text.toString(), sessionName, options,
					principal != null ? principal : currentPrincipal.get(), busyWait);
		}

	}

}
