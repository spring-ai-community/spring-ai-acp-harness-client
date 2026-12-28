package org.springaicommunity.acp.harness.process;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RecentItemsTests {

	private final RecentItems<String> items = new RecentItems<>(2);

	@Test
	void keepsTheLastFewOldestFirst() {
		items.add("one");
		items.add("two");
		items.add("three");

		assertThat(items.all()).containsExactly("two", "three");
	}

	@Test
	void waitsForTheFirstItem() {
		Thread.ofVirtual().start(() -> {
			try {
				Thread.sleep(50);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			items.add("late");
		});

		assertThat(items.awaitAny(Duration.ofSeconds(10))).containsExactly("late");
	}

	@Test
	void givesUpWhenNothingComes() {
		assertThat(items.awaitAny(Duration.ofMillis(20))).isEmpty();
	}

}
