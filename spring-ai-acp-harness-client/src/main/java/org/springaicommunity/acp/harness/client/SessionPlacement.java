package org.springaicommunity.acp.harness.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.AcpHarnessClientException;
import org.springaicommunity.acp.harness.config.PoolSettings;
import org.springaicommunity.acp.harness.mcp.McpScope;
import org.springaicommunity.acp.harness.session.SessionPrincipal;

/**
 * Which connection of {@link AcpHarnessClientPool} each session goes to, and the names
 * already placed.
 *
 * <p>
 * Everything here is decided under one lock, and nothing that waits for an agent is done
 * holding it: idle sessions are evicted, and a process that changes hands is closed, with
 * the lock released. So a slow agent delays the caller who needs it and nobody else.
 */
final class SessionPlacement {

	private static final Logger logger = LoggerFactory.getLogger(SessionPlacement.class);

	private final String runtimeId;

	private final PoolSettings pool;

	private final McpScope mcpScope;

	private final List<Place> places;

	private final Object lock = new Object();

	/**
	 * Which connection owns a given session name. The stickiness rule, made concrete.
	 * Guarded by {@link #lock}.
	 */
	private final Map<String, Place> assignment = new HashMap<>();

	/**
	 * Names whose session was already missing at the previous sweep. Guarded by
	 * {@link #lock}. See {@link #sweep()}.
	 */
	private final Set<String> missedLastSweep = new HashSet<>();

	/**
	 * @param requireOpen throws when the pool is closed
	 */
	SessionPlacement(String runtimeId, PoolSettings pool, McpScope mcpScope, Supplier<AcpHarnessClient> connect,
			Runnable requireOpen) {
		this.runtimeId = runtimeId;
		this.pool = pool;
		this.mcpScope = mcpScope;
		this.places = new ArrayList<>(pool.maxProcesses());
		for (int i = 0; i < pool.maxProcesses(); i++) {
			this.places.add(new Place(
					new PooledConnection(i, runtimeId, pool.maxRestarts(), connect, requireOpen, this::forgetNamesOn)));
		}
	}

	/** A connection, and who and what is on it. The fields are guarded by the lock. */
	private static final class Place {

		private final PooledConnection connection;

		/**
		 * Under {@link McpScope#PROCESS}, the principal this connection serves or last
		 * served; null before its first session.
		 */
		private @Nullable Served owner;

		/** Unnamed turns in flight. */
		private int unnamed;

		private Place(PooledConnection connection) {
			this.connection = connection;
		}

	}

	/**
	 * Who a connection serves under {@link McpScope#PROCESS}: a principal, or nobody. A
	 * record so that nobody compares equal to nobody and unequal to everyone else.
	 */
	private record Served(@Nullable SessionPrincipal principal) {
	}

	/** A connection chosen for one turn, and what to run once the turn is over. */
	record Lease(AcpHarnessClient client, Runnable release) {
	}

	// --- placing

	/**
	 * The client that owns {@code name}, assigning one if this is the first time.
	 *
	 * <p>
	 * The re-assertion afterwards is not belt and braces. Replacing a dead connection
	 * releases every name that was assigned to it, including this one, and without
	 * putting it back the very next call would assign the name afresh — to whichever
	 * connection is now least loaded, which is precisely <em>not</em> the one that just
	 * opened the session. The conversation would then exist twice, on two processes,
	 * under one name.
	 */
	AcpHarnessClient named(String name, @Nullable SessionPrincipal principal) {
		Place place = place(name, principal);
		AcpHarnessClient client = place.connection.client();
		synchronized (lock) {
			assignment.putIfAbsent(name, place);
		}
		return client;
	}

	/**
	 * The client an unnamed, throwaway turn should run on.
	 *
	 * <p>
	 * The turn holds its connection for its whole length: it takes no name, so under
	 * {@link McpScope#PROCESS} the process would otherwise look idle to a second
	 * principal, who would restart it mid-turn.
	 */
	Lease unnamed(@Nullable SessionPrincipal principal) {
		Place place = place(null, principal);
		Runnable release = () -> {
			synchronized (lock) {
				place.unnamed--;
			}
		};
		try {
			return new Lease(place.connection.client(), release);
		}
		catch (RuntimeException ex) {
			release.run();
			throw ex;
		}
	}

	/** Any usable client, for operations that are not about one session in particular. */
	AcpHarnessClient any() {
		AcpHarnessClient open = connected().findFirst().orElse(null);
		if (open != null) {
			return open;
		}
		// None is open, so all are as good, and nobody is served by opening one.
		Place place;
		synchronized (lock) {
			place = leastLoaded();
		}
		if (place == null) {
			throw full();
		}
		return place.connection.client();
	}

	private Place place(@Nullable String name, @Nullable SessionPrincipal principal) {
		Place found = tryPlace(name, principal);
		if (found == null) {
			// Full. One sweep, then say so plainly.
			sweep();
			found = tryPlace(name, principal);
		}
		if (found == null) {
			throw full();
		}
		return found;
	}

	private @Nullable Place tryPlace(@Nullable String name, @Nullable SessionPrincipal principal) {
		Place place;
		AcpHarnessClient displaced = null;
		synchronized (lock) {
			place = name == null ? null : assignment.get(name);
			if (place != null) {
				return place;
			}
			if (mcpScope == McpScope.PROCESS) {
				Served who = new Served(principal);
				place = serving(who);
				if (place != null) {
					displaced = handOver(place, who);
				}
			}
			else {
				place = leastLoaded();
			}
			if (place == null) {
				return null;
			}
			if (name == null) {
				place.unnamed++;
			}
			else {
				assignment.put(name, place);
			}
		}
		place.connection.close(displaced);
		return place;
	}

	/**
	 * Makes a place {@code who}'s. A process that last served someone else is given up
	 * before anyone can use the place again, so nothing it held carries across; closing
	 * it is left to the caller, without the lock.
	 *
	 * <p>
	 * Not counted against {@code max-restarts}: nothing failed.
	 */
	private @Nullable AcpHarnessClient handOver(Place place, Served who) {
		Served last = place.owner;
		place.owner = who;
		if (last == null || last.equals(who)) {
			return null;
		}
		logger.debug("Restarting connection {} to runtime '{}' before it serves another principal",
				place.connection.index(), runtimeId);
		return place.connection.detach();
	}

	/**
	 * The connection holding the fewest sessions, or null when all are full.
	 */
	private @Nullable Place leastLoaded() {
		List<Place> usable = places.stream().filter(place -> !place.connection.exhausted()).toList();
		if (usable.isEmpty()) {
			throw new AcpHarnessClientException("Every connection to runtime '" + runtimeId
					+ "' has exhausted its restart budget of " + pool.maxRestarts());
		}
		return leastLoaded(usable);
	}

	private @Nullable Place leastLoaded(List<Place> candidates) {
		Place best = null;
		int bestLoad = pool.maxSessionsPerProcess();
		for (Place place : candidates) {
			int load = place.connection.load();
			if (load < bestLoad) {
				best = place;
				bestLoad = load;
			}
		}
		return best;
	}

	/**
	 * The connection for a session of {@code who}'s, under {@link McpScope#PROCESS}: the
	 * least loaded of those already serving them, else an idle one, never used rather
	 * than one that has to be restarted. Null when every process is serving someone else,
	 * or is full.
	 */
	private @Nullable Place serving(Served who) {
		List<Place> usable = places.stream().filter(place -> !place.connection.exhausted()).toList();
		Place own = leastLoaded(usable.stream().filter(place -> who.equals(place.owner)).toList());
		if (own != null) {
			return own;
		}
		List<Place> idle = usable.stream().filter(this::idle).toList();
		return idle.stream()
			.filter(place -> place.owner == null)
			.findFirst()
			.orElseGet(() -> idle.stream().findFirst().orElse(null));
	}

	/** Holding no session, no name and no turn: free to serve another principal. */
	private boolean idle(Place place) {
		return place.unnamed == 0 && !assignment.containsValue(place) && place.connection.load() == 0;
	}

	private AcpHarnessCapacityException full() {
		if (mcpScope == McpScope.PROCESS) {
			return new AcpHarnessCapacityException("Runtime '" + runtimeId
					+ "' shares MCP servers across the sessions of "
					+ "a process, so each process serves one user at a time, and all " + pool.maxProcesses()
					+ " are serving others; close some sessions, or raise spring.ai.acp.harness.pool.max-processes");
		}
		return new AcpHarnessCapacityException("Runtime '" + runtimeId + "' is holding its maximum of "
				+ pool.capacity() + " sessions (" + pool.maxProcesses() + " process(es) × "
				+ pool.maxSessionsPerProcess() + "); close some, or raise spring.ai.acp.harness.pool");
	}

	/**
	 * Places {@code name} beside {@code source}, however busy the other connections are:
	 * the conversation to copy is in that process, up to the turn it may be running.
	 */
	AcpHarnessClient beside(String source, String name) {
		synchronized (lock) {
			Place place = assignment.get(source);
			AcpHarnessClient client = place == null ? null : place.connection.connected();
			if (place == null || client == null || !client.isAlive() || client.session(source) == null) {
				throw new IllegalStateException("Session '" + source + "' is not open, so it cannot be forked");
			}
			if (place.connection.load() >= pool.maxSessionsPerProcess()) {
				throw new AcpHarnessCapacityException("The process holding session '" + source + "' has its maximum of "
						+ pool.maxSessionsPerProcess() + " sessions, and a fork must share it; close some, or raise "
						+ "spring.ai.acp.harness.pool.max-sessions-per-process");
			}
			if (assignment.putIfAbsent(name, place) != null) {
				throw new IllegalStateException(
						"Session '" + name + "' is already open; choose another name for the fork");
			}
			return client;
		}
	}

	// --- looking up and letting go

	/** The client {@code name} is placed on, or null when it is on none that is open. */
	@Nullable
	AcpHarnessClient find(String name) {
		synchronized (lock) {
			Place place = assignment.get(name);
			return place == null ? null : place.connection.connected();
		}
	}

	/** Forgets where {@code name} was, and answers with the client it was on. */
	@Nullable
	AcpHarnessClient release(String name) {
		synchronized (lock) {
			Place place = assignment.remove(name);
			return place == null ? null : place.connection.connected();
		}
	}

	private void forgetNamesOn(PooledConnection connection) {
		synchronized (lock) {
			assignment.values().removeIf(place -> place.connection == connection);
		}
	}

	Stream<AcpHarnessClient> connected() {
		return places.stream().map(place -> place.connection.connected()).filter(Objects::nonNull);
	}

	/** Whether any connection can still be used, or built. */
	boolean usable() {
		return places.stream().anyMatch(place -> !place.connection.exhausted());
	}

	/**
	 * Closes idle sessions and forgets the names that held them.
	 *
	 * <p>
	 * A name is only forgotten after it has been missing across <em>two</em> sweeps, and
	 * that is not caution for its own sake. Assigning a name and opening its session are
	 * two steps, and a sweep landing between them would see a name whose session does not
	 * exist yet, forget the assignment, and send the very next call to whichever
	 * connection is now least loaded — the duplicate-conversation failure again, arriving
	 * only under timing. Two sweeps are minutes apart, which no session-open is.
	 *
	 * <p>
	 * Forgetting at all is about the map's size rather than the pool's capacity: load is
	 * counted from the sessions a connection actually holds, so a stale entry costs one
	 * map entry and nothing else.
	 */
	void sweep() {
		try {
			connected().forEach(AcpHarnessClient::evictIdleSessions);
			synchronized (lock) {
				assignment.entrySet().removeIf(entry -> gone(entry) && !missedLastSweep.add(entry.getKey()));
				missedLastSweep.retainAll(assignment.keySet());
			}
		}
		catch (RuntimeException ex) {
			logger.debug("Idle session sweep failed", ex);
		}
	}

	/** Whether the connection that owns this name no longer has its session. */
	private static boolean gone(Map.Entry<String, Place> entry) {
		AcpHarnessClient client = entry.getValue().connection.connected();
		return client == null || client.session(entry.getKey()) == null;
	}

	void close() {
		places.forEach(place -> place.connection.discard());
	}

}
