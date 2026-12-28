package org.springaicommunity.acp.harness.test;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * Minimal polling, so something that happens on another thread can be asserted without a
 * sleep.
 */
public final class Awaits {

	private static final Duration LIMIT = Duration.ofSeconds(10);

	private Awaits() {
	}

	/** Waits up to ten seconds for {@code condition}. */
	public static void until(BooleanSupplier condition) {
		until(condition, LIMIT);
	}

	/**
	 * Waits for {@code condition}.
	 * @throws AssertionError if it is not met within {@code limit}
	 */
	public static void until(BooleanSupplier condition, Duration limit) {
		long deadline = System.nanoTime() + limit.toNanos();
		while (System.nanoTime() < deadline) {
			if (condition.getAsBoolean()) {
				return;
			}
			Thread.onSpinWait();
		}
		throw new AssertionError("condition was not met within " + limit);
	}

}
