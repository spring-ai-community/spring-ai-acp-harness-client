package org.springaicommunity.acp.harness.workspace;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.config.EnvironmentSettings;
import org.springaicommunity.acp.harness.config.Validation;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Answers the {@code terminal/*} methods by running commands inside the workspace.
 *
 * <p>
 * Five things keep this from being a remote shell with extra steps. The command must be
 * permitted by {@link TerminalAccess}; its working directory goes through
 * {@link WorkspaceJail}, so an agent cannot run {@code rm} one directory up; it sees no
 * more of this JVM's environment than {@link EnvironmentSettings} lets the agent see, so
 * a terminal is not the way around that; output is captured into a bounded buffer and
 * reported {@code truncated} rather than growing without limit; and every process this
 * class started is killed when it is closed, so a turn that abandons a terminal does not
 * leak one.
 *
 * <p>
 * Output is drained on a virtual thread per terminal, which is not optional: a child
 * whose stdout pipe nobody reads blocks as soon as the OS buffer fills, and the symptom
 * is an agent waiting forever on a command that looked like it should have finished.
 */
public final class WorkspaceTerminals implements AutoCloseable {

	private static final Logger logger = LoggerFactory.getLogger(WorkspaceTerminals.class);

	private final WorkspaceJail jail;

	private final TerminalAccess access;

	private final EnvironmentSettings environment;

	private final Map<String, Terminal> terminals = new ConcurrentHashMap<>();

	private final AtomicLong ids = new AtomicLong();

	public WorkspaceTerminals(WorkspaceJail jail, TerminalAccess access) {
		this(jail, access, EnvironmentSettings.inherited());
	}

	/**
	 * @param environment how much of this JVM's environment a command starts with, before
	 * the variables the agent asked for
	 */
	public WorkspaceTerminals(WorkspaceJail jail, TerminalAccess access, EnvironmentSettings environment) {
		this.jail = jail;
		this.access = access == null ? TerminalAccess.disabled() : access;
		this.environment = environment == null ? EnvironmentSettings.inherited() : environment;
	}

	public Mono<AcpSchema.CreateTerminalResponse> create(AcpSchema.CreateTerminalRequest request) {
		return Mono.fromCallable(() -> {
			if (!access.enabled()) {
				throw new WorkspaceAccessException("This client does not lend the agent a terminal");
			}
			if (!access.permits(request.command())) {
				throw new WorkspaceAccessException(
						"Command '" + request.command() + "' is not in this client's terminal allowlist");
			}
			if (terminals.size() >= access.maxConcurrent()) {
				throw new WorkspaceAccessException("This client already has " + terminals.size() + " terminals open");
			}
			Path cwd = jail.directory(request.cwd());
			long limit = request.outputByteLimit() == null ? access.outputByteLimit()
					: Math.min(request.outputByteLimit(), access.outputByteLimit());

			String id = "term-" + ids.incrementAndGet();
			Terminal terminal = Terminal.start(id, request, cwd, limit, environment);
			terminals.put(id, terminal);
			logger.debug("Started terminal {} running '{}' in {}", id, request.command(), cwd);
			return new AcpSchema.CreateTerminalResponse(id);
		}).subscribeOn(Schedulers.boundedElastic());
	}

	public Mono<AcpSchema.TerminalOutputResponse> output(AcpSchema.TerminalOutputRequest request) {
		return Mono.fromCallable(() -> require(request.terminalId()).snapshot());
	}

	/**
	 * Waits for the command to finish.
	 *
	 * <p>
	 * Reactive rather than blocking on purpose: the agent may keep talking while a build
	 * runs, and a blocked handler thread would hold up everything else on the connection.
	 * The timeout is the client's, not the agent's — an agent that asked to wait forever
	 * would otherwise pin a process for the life of the JVM.
	 */
	public Mono<AcpSchema.WaitForTerminalExitResponse> waitForExit(AcpSchema.WaitForTerminalExitRequest request) {
		Terminal terminal = require(request.terminalId());
		return Mono.fromFuture(terminal.process.onExit())
			.timeout(access.commandTimeout())
			.map(exited -> new AcpSchema.WaitForTerminalExitResponse(exited.exitValue(), null))
			.onErrorResume(TimeoutException.class, ex -> {
				logger.warn("Terminal {} exceeded {}; killing it", terminal.id, access.commandTimeout());
				terminal.kill();
				return Mono.just(new AcpSchema.WaitForTerminalExitResponse(null, "SIGKILL"));
			});
	}

	public Mono<AcpSchema.KillTerminalCommandResponse> kill(AcpSchema.KillTerminalCommandRequest request) {
		return Mono.fromCallable(() -> {
			require(request.terminalId()).kill();
			return new AcpSchema.KillTerminalCommandResponse();
		});
	}

	public Mono<AcpSchema.ReleaseTerminalResponse> release(AcpSchema.ReleaseTerminalRequest request) {
		return Mono.fromCallable(() -> {
			Terminal terminal = terminals.remove(request.terminalId());
			if (terminal != null) {
				terminal.kill();
			}
			return new AcpSchema.ReleaseTerminalResponse();
		});
	}

	/** How many terminals are currently held. Exposed for tests and diagnostics. */
	public int openCount() {
		return terminals.size();
	}

	@Override
	public void close() {
		terminals.values().forEach(Terminal::kill);
		terminals.clear();
	}

	private Terminal require(String terminalId) {
		Terminal terminal = terminals.get(terminalId);
		if (terminal == null) {
			throw new WorkspaceAccessException("No such terminal '" + terminalId + "'");
		}
		return terminal;
	}

	/** One running command and the bounded buffer its output goes into. */
	private static final class Terminal {

		private final String id;

		private final Process process;

		private final long byteLimit;

		/** The latest output; {@link #trim} holds it to {@link #byteLimit}. */
		private final StringBuilder output = new StringBuilder();

		private long outputBytes;

		private volatile boolean truncated;

		private Terminal(String id, Process process, long byteLimit) {
			this.id = id;
			this.process = process;
			this.byteLimit = byteLimit;
		}

		private static Terminal start(String id, AcpSchema.CreateTerminalRequest request, Path cwd, long byteLimit,
				EnvironmentSettings environment) {
			List<String> command = new ArrayList<>();
			command.add(request.command());
			if (request.args() != null) {
				command.addAll(request.args());
			}

			ProcessBuilder builder = new ProcessBuilder(command).directory(cwd.toFile());
			environment.narrow(builder.environment());
			if (request.env() != null) {
				request.env().forEach(variable -> {
					Validation.requireEnvName(variable.name());
					builder.environment().put(variable.name(), variable.value() == null ? "" : variable.value());
				});
			}
			// The agent asked for one stream of output, and interleaving is what a
			// terminal does.
			builder.redirectErrorStream(true);

			Process started;
			try {
				started = builder.start();
			}
			catch (IOException ex) {
				throw new WorkspaceAccessException("Could not start '" + request.command() + "'", ex);
			}
			Terminal terminal = new Terminal(id, started, byteLimit);
			terminal.drain();
			return terminal;
		}

		private void drain() {
			Thread.ofVirtual().name("acp-terminal-" + id).start(() -> {
				// A reader keeps the bytes of a character that a read cut in half until
				// the rest of it arrives.
				try (Reader in = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
					char[] buffer = new char[8192];
					int read;
					while ((read = in.read(buffer)) >= 0) {
						append(buffer, read);
					}
				}
				catch (IOException ex) {
					logger.debug("Terminal {} output stream closed: {}", id, ex.getMessage());
				}
			});
		}

		/**
		 * Trims only at twice the limit, so that a command writing far more than the
		 * limit does not have the whole buffer moved for every chunk.
		 */
		private synchronized void append(char[] chunk, int length) {
			output.append(chunk, 0, length);
			for (int i = 0; i < length; i++) {
				outputBytes += utf8Bytes(chunk[i]);
			}
			if (outputBytes / 2 > byteLimit) {
				trim();
			}
		}

		/**
		 * Drops the earliest output past the limit: ACP has the client truncate from the
		 * beginning, at a character boundary, because the end is where a command says how
		 * it went.
		 */
		private void trim() {
			int dropped = 0;
			while (dropped < output.length()
					&& (outputBytes > byteLimit || Character.isLowSurrogate(output.charAt(dropped)))) {
				outputBytes -= utf8Bytes(output.charAt(dropped++));
				truncated = true;
			}
			output.delete(0, dropped);
		}

		/** A surrogate is half of a character that takes four bytes. */
		private static int utf8Bytes(char c) {
			if (c < 0x80) {
				return 1;
			}
			return c < 0x800 || Character.isSurrogate(c) ? 2 : 3;
		}

		private synchronized AcpSchema.TerminalOutputResponse snapshot() {
			trim();
			AcpSchema.TerminalExitStatus status = process.isAlive() ? null
					: new AcpSchema.TerminalExitStatus(process.exitValue(), null);
			return new AcpSchema.TerminalOutputResponse(output.toString(), truncated, status);
		}

		private void kill() {
			if (!process.isAlive()) {
				return;
			}
			process.destroy();
			try {
				if (!process.waitFor(2, TimeUnit.SECONDS)) {
					process.destroyForcibly();
				}
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				process.destroyForcibly();
			}
		}

	}

}
