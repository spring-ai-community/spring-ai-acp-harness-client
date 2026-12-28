package org.springaicommunity.acp.harness;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The client is built from the other packages, so none of them may need it back.
 */
class PackageDependencyTests {

	private static final Path SOURCES = Path.of("src/main/java/org/springaicommunity/acp/harness");

	@Test
	void onlyTheLegacyFacadeDependsOnTheClient() throws IOException {
		try (Stream<Path> files = Files.walk(SOURCES)) {
			List<Path> offenders = files.filter(file -> file.toString().endsWith(".java"))
				.filter(file -> !file.startsWith(SOURCES.resolve("client")))
				.filter(file -> !file.startsWith(SOURCES.resolve("executor")))
				.filter(PackageDependencyTests::importsTheClient)
				.toList();

			assertThat(offenders).isEmpty();
		}
	}

	private static boolean importsTheClient(Path file) {
		try {
			return Files.readString(file).contains("import org.springaicommunity.acp.harness.client.");
		}
		catch (IOException ex) {
			throw new java.io.UncheckedIOException(ex);
		}
	}

}
