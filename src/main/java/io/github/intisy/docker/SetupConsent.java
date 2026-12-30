package io.github.intisy.docker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Console;
import java.io.IOException;
import java.util.function.Function;

/**
 * Decides whether the library may change the system. {@value #ALLOW}{@code =true} is consent and any
 * other value of it is refusal. When it is unset the user is asked on the console, and no console or
 * no answer is refusal. {@value #ASK} can only refuse: {@code false} wins over everything else, and
 * {@code true} is the same as leaving it unset.
 *
 * @author Finn Birich
 */
final class SetupConsent {

    static final String ALLOW = "docker.allow.system.changes";
    static final String ASK = "docker.auto.setup";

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
        if (isForbidden()) {
            return false;
        }
        String allowed = System.getProperty(ALLOW);
        if (allowed != null) {
            return isTrue(allowed);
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
                + " " + howToAllow() + " to let docker-java do it, or do it yourself: " + manualSteps;
    }

    static String howToAllow() {
        return "Set -D" + ALLOW + "=true"
                + (isForbidden() ? " and remove -D" + ASK + "=" + System.getProperty(ASK) : "");
    }

    private static boolean isForbidden() {
        String asking = System.getProperty(ASK);
        return asking != null && !isTrue(asking);
    }

    private static boolean isTrue(String setting) {
        return "true".equalsIgnoreCase(setting.trim());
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
        return ask(Console.class, console, terminal -> terminal.readLine("%s", question));
    }

    static <T> String ask(Class<T> type, T console, Function<T, String> readLine) {
        return console != null && isTerminal(type, console) ? readLine.apply(console) : null;
    }

    /**
     * @implNote From Java 22 on {@link System#console()} may return a console over redirected streams,
     * and only {@code Console.isTerminal()}, new in that version, tells the two apart.
     */
    private static <T> boolean isTerminal(Class<T> type, T console) {
        try {
            return (Boolean) type.getMethod("isTerminal").invoke(console);
        } catch (NoSuchMethodException e) {
            return true;
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }
}
