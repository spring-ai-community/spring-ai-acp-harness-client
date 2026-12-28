package org.springaicommunity.acp.harness.boot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webflux.autoconfigure.WebFluxAutoConfiguration;
import org.springframework.boot.http.codec.autoconfigure.CodecsAutoConfiguration;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.test.FakeAcpHarnessClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The optional endpoint, and mostly the things it refuses.
 *
 * <p>
 * Every test here runs without a {@code Principal}, because that is what an
 * unauthenticated caller looks like to WebFlux and the endpoint's whole posture is about
 * what such a caller can do.
 */
class AcpControllerTests {

	private final ReactiveWebApplicationContextRunner runner = new ReactiveWebApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(CodecsAutoConfiguration.class, WebFluxAutoConfiguration.class,
				AcpWebFluxAutoConfiguration.class))
		.withUserConfiguration(StubAcpHarnessClient.class)
		.withPropertyValues("spring.ai.acp.harness.controller.enabled=true");

	@Test
	@DisplayName("no controller unless the application asked for one")
	void offByDefault() {
		new ReactiveWebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(AcpWebFluxAutoConfiguration.class))
			.withUserConfiguration(StubAcpHarnessClient.class)
			.run(context -> assertThat(context).doesNotHaveBean(AcpController.class));
	}

	@Test
	@DisplayName("an unauthenticated request is refused by default")
	void requiresAuthentication() {
		runner.run(context -> client(context).post()
			.uri("/api/acp/prompt")
			.contentType(MediaType.APPLICATION_JSON)
			.bodyValue(body("hello"))
			.exchange()
			.expectStatus()
			.isEqualTo(HttpStatus.UNAUTHORIZED));
	}

	@Test
	@DisplayName("a prompt runs and comes back with the assistant's text")
	void promptsWhenAllowed() {
		runner.withPropertyValues("spring.ai.acp.harness.controller.allow-unauthenticated=true")
			.run(context -> client(context).post()
				.uri("/api/acp/prompt")
				.contentType(MediaType.APPLICATION_JSON)
				.bodyValue(body("hello"))
				.exchange()
				.expectStatus()
				.isOk()
				.expectBody()
				.jsonPath("$.content")
				.isEqualTo("ok")
				.jsonPath("$.stopReason")
				.isEqualTo("END_TURN"));
	}

	@Test
	@DisplayName("an empty prompt is a bad request, not a turn")
	void rejectsAnEmptyPrompt() {
		runner.withPropertyValues("spring.ai.acp.harness.controller.allow-unauthenticated=true")
			.run(context -> client(context).post()
				.uri("/api/acp/prompt")
				.contentType(MediaType.APPLICATION_JSON)
				.bodyValue(body("   "))
				.exchange()
				.expectStatus()
				.isBadRequest());
	}

	@Test
	@DisplayName("a prompt over the size limit is refused")
	void rejectsAnOversizePrompt() {
		runner
			.withPropertyValues("spring.ai.acp.harness.controller.allow-unauthenticated=true",
					"spring.ai.acp.harness.controller.max-prompt-chars=10")
			.run(context -> client(context).post()
				.uri("/api/acp/prompt")
				.contentType(MediaType.APPLICATION_JSON)
				.bodyValue(body("x".repeat(11)))
				.exchange()
				.expectStatus()
				.isEqualTo(HttpStatus.CONTENT_TOO_LARGE));
	}

	/**
	 * The one that matters most. Credentials are fixed when the agent process starts, but
	 * a request that could name its own model could still spend the application's budget
	 * on a model nobody chose, so overrides are off until an application turns them on.
	 */
	@Test
	@DisplayName("a request naming its own model is refused unless overrides are enabled")
	void rejectsRequestOverrides() {
		runner.withPropertyValues("spring.ai.acp.harness.controller.allow-unauthenticated=true")
			.run(context -> client(context).post()
				.uri("/api/acp/prompt")
				.contentType(MediaType.APPLICATION_JSON)
				.bodyValue("{\"prompt\":\"hi\",\"model\":\"gpt-6-astra\"}")
				.exchange()
				.expectStatus()
				.isBadRequest());
	}

	@Test
	@DisplayName("a timeout longer than the endpoint allows is refused")
	void rejectsAnOversizeTimeout() {
		runner
			.withPropertyValues("spring.ai.acp.harness.controller.allow-unauthenticated=true",
					"spring.ai.acp.harness.controller.max-timeout=1m")
			.run(context -> client(context).post()
				.uri("/api/acp/prompt")
				.contentType(MediaType.APPLICATION_JSON)
				.bodyValue("{\"prompt\":\"hi\",\"timeout\":\"PT10M\"}")
				.exchange()
				.expectStatus()
				.isBadRequest());
	}

	/** The list comes from the client's open sessions, which every agent has. */
	@Test
	@DisplayName("listing sessions does not need the agent to implement session/list")
	void listsSessionsWithoutSessionList() {
		runner.withPropertyValues("spring.ai.acp.harness.controller.allow-unauthenticated=true")
			.run(context -> client(context).get()
				.uri("/api/acp/sessions")
				.exchange()
				.expectStatus()
				.isOk()
				.expectBody()
				.json("[]"));
	}

	@Test
	@DisplayName("health is unauthenticated and says which runtime answered")
	void healthIsOpen() {
		runner.run(context -> client(context).get()
			.uri("/api/acp/health")
			.exchange()
			.expectStatus()
			.isOk()
			.expectBody()
			.jsonPath("$.available")
			.isEqualTo(true)
			.jsonPath("$.runtime")
			.isEqualTo("fake"));
	}

	@Test
	@DisplayName("the path can be moved")
	void pathIsConfigurable() {
		runner.withPropertyValues("spring.ai.acp.harness.controller.path=/agent")
			.run(context -> client(context).get().uri("/agent/health").exchange().expectStatus().isOk());
	}

	private static WebTestClient client(org.springframework.context.ApplicationContext context) {
		return WebTestClient.bindToApplicationContext(context).build();
	}

	private static String body(String prompt) {
		return "{\"prompt\":\"" + prompt + "\"}";
	}

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties(AcpProperties.class)
	static class StubAcpHarnessClient {

		@Bean
		AcpHarnessClient acpHarnessClient() {
			return new FakeAcpHarnessClient();
		}

	}

}
