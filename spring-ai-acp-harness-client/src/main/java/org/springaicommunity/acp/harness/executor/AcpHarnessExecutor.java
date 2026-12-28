package org.springaicommunity.acp.harness.executor;

import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;

/**
 * The {@code GooseExecutor} shape, vendor-neutral, for applications moving off
 * {@code goose-buildpack}.
 *
 * <p>
 * Signature-for-signature what that interface had, so the migration is a rename and a
 * change of option type rather than a rewrite: {@code GooseExecutor} becomes
 * {@code AcpHarnessExecutor} and {@code GooseOptions} becomes {@link AcpHarnessOptions}.
 * What an application gets in return for the rename is that
 * {@code spring.ai.acp.harness.runtime} now decides which agent answers.
 *
 * <p>
 * Two methods did not come across, both because they were Goose's rather than the
 * protocol's. {@code getConfiguration()} returned a parsed
 * {@code ~/.config/goose/config.yaml}, which no other agent has; what an application
 * actually wanted from it — which model am I really using — is
 * {@code AcpHarnessClient.openSession(name).configuration()}, and it is the negotiated
 * truth rather than a file. {@code executeInSessionStreamingJson} did come across,
 * because its event vocabulary is what existing consumers parse.
 *
 * <p>
 * New code should use {@code AcpHarnessClient} instead. This interface exists to make a
 * migration cheap, not to be the nicer of the two: it is blocking, it returns strings,
 * and it cannot express a tool call or a plan.
 *
 * @deprecated since 0.10.0, to be removed in a later release: use
 * {@code AcpHarnessClient}
 */
@Deprecated(since = "0.10.0", forRemoval = true)
public interface AcpHarnessExecutor {

	/** Runs one prompt in a throwaway session and returns the assistant's text. */
	String execute(String prompt);

	String execute(String prompt, AcpHarnessOptions options);

	CompletableFuture<String> executeAsync(String prompt);

	CompletableFuture<String> executeAsync(String prompt, AcpHarnessOptions options);

	/**
	 * Streams the assistant's text as it arrives.
	 *
	 * <p>
	 * The stream owns a running turn, so it must be closed — closing it early cancels the
	 * turn on the agent rather than leaving it to finish unobserved.
	 *
	 * <pre>{@code
	 * try (Stream<String> lines = executor.executeStreaming("analyse this")) {
	 *     lines.forEach(System.out::println);
	 * }
	 * }</pre>
	 */
	Stream<String> executeStreaming(String prompt);

	Stream<String> executeStreaming(String prompt, AcpHarnessOptions options);

	/** Whether the agent is connected and usable. */
	boolean isAvailable();

	/** The agent's own version string, or null if it did not give one. */
	@Nullable
	String getVersion();

	/**
	 * Runs a prompt in a named session.
	 *
	 * <p>
	 * {@code resume} is accepted for source compatibility and deliberately not honoured
	 * as written: a known name always continues its conversation and an unknown one
	 * always starts one. That was already true in the wrapper, for the reason that
	 * survives the move — a caller retrying its first message sends {@code resume=false}
	 * a second time, and taking it literally would throw away the context the first
	 * attempt established.
	 */
	String executeInSession(String sessionName, String prompt, boolean resume);

	String executeInSession(String sessionName, String prompt, boolean resume, AcpHarnessOptions options);

	Stream<String> executeInSessionStreaming(String sessionName, String prompt, boolean resume);

	Stream<String> executeInSessionStreaming(String sessionName, String prompt, boolean resume,
			AcpHarnessOptions options);

	/**
	 * Streams a named session's turn as the newline-delimited JSON the buildpack's
	 * consumers parse: {@code message}, {@code notification} and a terminal
	 * {@code complete}.
	 */
	Stream<String> executeInSessionStreamingJson(String sessionName, String prompt, boolean resume);

	Stream<String> executeInSessionStreamingJson(String sessionName, String prompt, boolean resume,
			AcpHarnessOptions options);

}
