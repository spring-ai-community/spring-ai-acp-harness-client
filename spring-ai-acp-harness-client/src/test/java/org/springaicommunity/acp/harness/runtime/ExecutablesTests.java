package org.springaicommunity.acp.harness.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

@DisabledOnOs(OS.WINDOWS)
class ExecutablesTests {

	private static final String VARIABLE = "AGENT_CLI_PATH";

	@TempDir
	Path directory;

	@Test
	void unsetOrBlankNamesNothing() {
		assertThat(Executables.fromEnvironment(VARIABLE, Map.<String, String>of()::get)).isNull();
		assertThat(Executables.fromEnvironment(VARIABLE, Map.of(VARIABLE, " ")::get)).isNull();
	}

	@Test
	void namesAnExecutableFile() throws IOException {
		Path agent = Files.createFile(directory.resolve("agent"),
				PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));

		assertThat(Executables.fromEnvironment(VARIABLE, Map.of(VARIABLE, agent.toString())::get))
			.contains(agent.toString());
	}

	@Test
	void refusesAFileThatIsNotExecutable() throws IOException {
		Path agent = Files.createFile(directory.resolve("agent"));

		assertThatIllegalStateException()
			.isThrownBy(() -> Executables.fromEnvironment(VARIABLE, Map.of(VARIABLE, agent.toString())::get))
			.withMessageContaining(VARIABLE)
			.withMessageContaining(agent.toString());
	}

	@Test
	void findsABareNameOnThePath() throws IOException {
		Path bin = Files.createDirectory(directory.resolve("bin"));
		executable(bin.resolve("agent"));

		assertThat(Executables.isLaunchable("agent", "/nowhere:" + bin, ":", false)).isTrue();
		assertThat(Executables.isLaunchable("npx", "/nowhere:" + bin, ":", false)).isFalse();
	}

	@Test
	void aPathMustNameAnExecutableFile() throws IOException {
		Path agent = executable(directory.resolve("agent"));
		Path plain = Files.createFile(directory.resolve("plain"));

		assertThat(Executables.isLaunchable(agent.toString(), "/nowhere", ":", false)).isTrue();
		assertThat(Executables.isLaunchable(plain.toString(), "/nowhere", ":", false)).isFalse();
		assertThat(Executables.isLaunchable(directory.toString(), "/nowhere", ":", false)).isFalse();
		assertThat(Executables.isLaunchable(directory.resolve("missing").toString(), "/nowhere", ":", false)).isFalse();
	}

	@Test
	@DisplayName("a directory on the PATH is not a program, even if it has the name")
	void aDirectoryOnThePathIsNotAProgram() throws IOException {
		Path bin = Files.createDirectory(directory.resolve("bin"));
		Files.createDirectory(bin.resolve("agent"));

		assertThat(Executables.isLaunchable("agent", bin.toString(), ":", false)).isFalse();
	}

	@Test
	@DisplayName("says yes wherever the lookup is not Java's to predict")
	void doesNotSecondGuessWhatItCannotPredict() {
		assertThat(Executables.isLaunchable("npx", null, ":", false)).isTrue();
		assertThat(Executables.isLaunchable("npx", " ", ":", false)).isTrue();
		assertThat(Executables.isLaunchable("npx", "C:\\nowhere", ";", true)).isTrue();
	}

	private static Path executable(Path path) throws IOException {
		return Files.createFile(path,
				PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
	}

}
