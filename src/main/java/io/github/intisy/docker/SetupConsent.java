package io.github.intisy.docker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Console;
import java.io.IOException;

/**
 * Decides whether the library may change the system. The system property {@value #PROPERTY} decides
 * when it is set: {@code true} is consent, any other value is refusal. When it is unset the user is
 * asked on the console, and no console or no answer is refusal.
 *
 * @author Finn Birich
 */
final class SetupConsent {

    static final String PROPERTY = "docker.auto.setup";

    private static final Logger log = LoggerFactory.getLogger(SetupConsent.class);

    interface Terminal {
        /** Returns the answer, or null when nobody can give one. */
        String ask(String question) throws IOException;
    }

    private final Terminal terminal;

    SetupConsent() {
        this(SetupConsent::askOnConsole);
    }

    SetupConsent(Terminal terminal) {
        this.terminal = terminal;
    }

    boolean isGiven(String action) {
        String setting = System.getProperty(PROPERTY);
        if (setting != null) {
            return "true".equalsIgnoreCase(setting.trim());
        }
        try {
            return isYes(terminal.ask(question(action)));
        } catch (IOException e) {
            log.debug("Failed to read the answer: {}", e.getMessage());
            return false;
        }
    }

    static String refusal(String problem, String manualSteps) {
        return problem + " This changes your system, and nobody agreed to it."
                + " Set -D" + PROPERTY + "=true to let docker-java do it, or do it yourself: " + manualSteps;
    }

    private static String question(String action) {
        return String.format("%n=== One-time setup required ===%n%s%nDo this now? [y/N] ", action);
    }

    private static boolean isYes(String answer) {
        if (answer == null) {
            return false;
        }
        String word = answer.trim();
        return word.equalsIgnoreCase("y") || word.equalsIgnoreCase("yes");
    }

    private static String askOnConsole(String question) {
        Console console = System.console();
        return console != null && isTerminal(console) ? console.readLine("%s", question) : null;
    }

    /**
     * @implNote From Java 22 on {@link System#console()} may return a console over redirected streams,
     * and only {@code Console.isTerminal()}, new in that version, tells the two apart.
     */
    private static boolean isTerminal(Console console) {
        try {
            return (Boolean) Console.class.getMethod("isTerminal").invoke(console);
        } catch (NoSuchMethodException e) {
            return true;
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }
}
