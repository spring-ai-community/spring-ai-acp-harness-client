package org.springaicommunity.acp.harness.client;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.AcpHarnessClientException;

/**
 * One connection's worth of {@link AcpHarnessClientPool}: at most one live
 * {@link AcpHarnessClient}, and the budget for replacing it.
 */
final class PooledConnection {

	private static final Logger logger = LoggerFactory.getLogger(PooledConnection.class);

	private final int index;

	private final String runtimeId;

	private final int maxRestarts;

	private final Supplier<AcpHarnessClient> connect;

	private final Runnable requireOpen;

	private final Consumer<PooledConnection> onReplaced;

	/**
	 * Held while an agent is started or replaced, which can take as long as a timeout.
	 */
	private final Object lock = new Object();

	/** Atomic because {@link #discard} takes it without {@link #lock}. */
	private final AtomicReference<@Nullable AcpHarnessClient> client = new AtomicReference<>();

	private volatile int restarts;

	/**
	 * @param requireOpen throws when the pool is closed
	 * @param onReplaced told when the live client is given up, and its sessions with it
	 */
	PooledConnection(int index, String runtimeId, int maxRestarts, Supplier<AcpHarnessClient> connect,
			Runnable requireOpen, Consumer<PooledConnection> onReplaced) {
		this.index = index;
		this.runtimeId = runtimeId;
		this.maxRestarts = maxRestarts;
		this.connect = connect;
		this.requireOpen = requireOpen;
		this.onReplaced = onReplaced;
	}

	int index() {
		return index;
	}

	/** The live client, or null when none is open. */
	@Nullable
	AcpHarnessClient connected() {
		return client.get();
	}

	/**
	 * How many sessions the agent holds. Open sessions rather than assigned names, which
	 * is what makes throwaway turns count: they never take a name, but they do occupy the
	 * agent for the length of a turn.
	 */
	int load() {
		AcpHarnessClient current = client.get();
		return current == null ? 0 : current.sessions().open().size();
	}

	boolean exhausted() {
		return restarts > maxRestarts;
	}

	/**
	 * The live client, building or rebuilding it as needed.
	 *
	 * <p>
	 * Under a lock because two threads finding a dead connection at the same moment would
	 * otherwise start two agents and keep one, and the one they discarded would be a
	 * process nobody closes.
	 *
	 * <p>
	 * Closing the pool does not take that lock, so shutdown never waits on an agent that
	 * is slow to start. Instead the pool marks itself closed and then takes the client,
	 * while this publishes the client and then checks whether the pool is closed. At
	 * least one of them sees the other, and because taking is an atomic swap, exactly one
	 * of them ends up holding the client to close.
	 */
	AcpHarnessClient client() {
		synchronized (lock) {
			requireOpen.run();
			AcpHarnessClient current = client.get();
			if (current != null && current.isAlive()) {
				return current;
			}
			if (current != null) {
				logger.warn("Connection {} to runtime '{}' is no longer alive; replacing it", index, runtimeId);
				discard();
				restarts++;
				if (exhausted()) {
					throw new AcpHarnessClientException("Connection " + index + " to runtime '" + runtimeId
							+ "' has been replaced " + maxRestarts + " times and is being left down");
				}
			}
			AcpHarnessClient connected = connect.get();
			client.set(connected);
			try {
				requireOpen.run();
			}
			catch (RuntimeException ex) {
				discard();
				throw ex;
			}
			return connected;
		}
	}

	/**
	 * Closes the client, so the next use starts a fresh agent. Not counted as a restart.
	 */
	void discard() {
		close(detach());
	}

	/** Gives the client up at once, leaving it to the caller to {@link #close}. */
	@Nullable
	AcpHarnessClient detach() {
		AcpHarnessClient current = client.getAndSet(null);
		if (current != null) {
			onReplaced.accept(this);
		}
		return current;
	}

	/** Closes a client given up by {@link #detach}, which waits for its agent. */
	void close(@Nullable AcpHarnessClient detached) {
		if (detached == null) {
			return;
		}
		try {
			detached.close();
		}
		catch (RuntimeException ex) {
			logger.debug("Closing connection {} to runtime '{}' failed", index, runtimeId, ex);
		}
	}

}
