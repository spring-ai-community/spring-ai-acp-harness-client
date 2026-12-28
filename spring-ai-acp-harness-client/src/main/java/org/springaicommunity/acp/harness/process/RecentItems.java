package org.springaicommunity.acp.harness.process;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The last few of something an agent keeps producing, such as lines of output: enough to
 * explain a failure, and no more.
 */
public final class RecentItems<T> {

	private final int capacity;

	private final Deque<T> items = new ArrayDeque<>();

	private final ReentrantLock lock = new ReentrantLock();

	private final Condition added = this.lock.newCondition();

	public RecentItems(int capacity) {
		this.capacity = capacity;
	}

	/** Keeps {@code item}, forgetting the oldest when there is no room. */
	public void add(T item) {
		this.lock.lock();
		try {
			if (this.items.size() == this.capacity) {
				this.items.removeFirst();
			}
			this.items.addLast(item);
			this.added.signalAll();
		}
		finally {
			this.lock.unlock();
		}
	}

	/** What is kept now, oldest first. */
	public List<T> all() {
		this.lock.lock();
		try {
			return List.copyOf(this.items);
		}
		finally {
			this.lock.unlock();
		}
	}

	/**
	 * What is kept, waiting up to {@code timeout} for the first item. Empty when none
	 * came, or when the thread was interrupted, which stays flagged.
	 */
	public List<T> awaitAny(Duration timeout) {
		this.lock.lock();
		try {
			long remaining = timeout.toNanos();
			while (this.items.isEmpty() && remaining > 0) {
				remaining = this.added.awaitNanos(remaining);
			}
			return List.copyOf(this.items);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return all();
		}
		finally {
			this.lock.unlock();
		}
	}

}
