package org.springaicommunity.acp.harness.runtime;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.UnaryOperator;

import org.jspecify.annotations.Nullable;

/**
 * Finds an agent's executable named by an environment variable, as a buildpack or an
 * operator exports one, and says whether a command can be started at all.
 */
public final class Executables {

	private Executables() {
	}

	/**
	 * The executable {@code variable} names, or null when it is unset or blank.
	 *
	 * <p>
	 * Checked here rather than left to process start, so that the failure, when there is
	 * one, names the variable and the file rather than surfacing as a bare
	 * {@code IOException}.
	 * @throws IllegalStateException if the variable names something that is not an
	 * executable file
	 */
	public static @Nullable String fromEnvironment(String variable) {
		return fromEnvironment(variable, System::getenv);
	}

	/** Same, or {@code otherwise} when the variable is unset or blank. */
	public static String fromEnvironment(String variable, String otherwise) {
		String configured = fromEnvironment(variable);
		return configured == null ? otherwise : configured;
	}

	static @Nullable String fromEnvironment(String variable, UnaryOperator<@Nullable String> environment) {
		String configured = environment.apply(variable);
		if (configured == null || configured.isBlank()) {
			return null;
		}
		Path path = Path.of(configured);
		if (!Files.isExecutable(path)) {
			throw new IllegalStateException(
					variable + " points at '" + configured + "', which is not an executable file");
		}
		return path.toString();
	}

	/**
	 * Whether this JVM could start {@code command}: a path to an executable file, or a
	 * bare name found on this JVM's own {@code PATH}.
	 *
	 * <p>
	 * The JVM's {@code PATH}, not the agent's, because that is where Java looks a bare
	 * name up; an agent's tier-3 {@code env.PATH} reaches what the agent runs, not the
	 * agent itself. Errs towards yes wherever the lookup is not Java's to predict: on
	 * Windows, which adds extensions of its own, and with no {@code PATH} at all.
	 */
	public static boolean isLaunchable(String command) {
		return isLaunchable(command, System.getenv("PATH"), File.pathSeparator, isWindows());
	}

	static boolean isLaunchable(String command, @Nullable String path, String pathSeparator, boolean windows) {
		if (windows) {
			return true;
		}
		if (command.indexOf('/') >= 0) {
			return isExecutableFile(command);
		}
		if (path == null || path.isBlank()) {
			return true;
		}
		for (String directory : path.split(pathSeparator, -1)) {
			// An empty entry is the working directory, as the shell and Java read it.
			if (isExecutableFile(directory.isEmpty() ? command : directory + "/" + command)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isExecutableFile(String candidate) {
		try {
			Path path = Path.of(candidate);
			return Files.isRegularFile(path) && Files.isExecutable(path);
		}
		catch (InvalidPathException ex) {
			return false;
		}
	}

	private static boolean isWindows() {
		return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
	}

}
