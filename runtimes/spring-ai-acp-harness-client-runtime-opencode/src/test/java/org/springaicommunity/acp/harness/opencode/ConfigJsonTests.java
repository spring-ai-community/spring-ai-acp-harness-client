package org.springaicommunity.acp.harness.opencode;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigJsonTests {

	private static Map<?, ?> written(Map<String, Object> config) {
		return new JsonMapper().readValue(OpenCodeRuntime.json(config), Map.class);
	}

	@Test
	void whatItWritesReadsBackTheSame() {
		Map<String, Object> config = Map.of("theme", "system", "share", false, "count", 2, "mcp",
				Map.of("enabled", true), "tools", List.of("a", "b"), "quoted", "a\"b\nc");

		assertThat(written(config)).isEqualTo(config);
	}

	@Test
	void numbersAndBooleansThatArrivedAsTextStillLandAsNumbersAndBooleans() {
		assertThat(written(Map.of("share", "false", "count", "2", "ratio", "0.5")))
			.isEqualTo(Map.of("share", false, "count", 2, "ratio", 0.5));
	}

	@Test
	void textThatOnlyLooksLikeANumberStaysText() {
		assertThat(written(Map.of("id", "007"))).isEqualTo(Map.of("id", "007"));
	}

}
