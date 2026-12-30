package io.github.intisy.docker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
public class SetupConsentTest {

    private static final SetupConsent NEVER_ASKED = new SetupConsent(question -> fail("asked although a setting decides"));

    @RegisterExtension
    final SetupSettings settings = new SetupSettings();

    @Test
    @DisplayName("no answer means no")
    void noAnswerMeansNo() {
        assertFalse(new SetupConsent(question -> null).isGiven("Change the system."));
    }

    @Test
    @DisplayName("a failing terminal means no")
    void failingTerminalMeansNo() {
        assertFalse(new SetupConsent(question -> {
            throw new IOException("closed");
        }).isGiven("Change the system."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "n", "no", "maybe"})
    @DisplayName("anything but yes means no")
    void otherAnswersMeanNo(String answer) {
        assertFalse(new SetupConsent(question -> answer).isGiven("Change the system."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"y", "Y", "yes", " YES "})
    @DisplayName("yes means yes, and the question names the action")
    void yesMeansYes(String answer) {
        assertTrue(new SetupConsent(question -> question.contains("Change the system.") ? answer : null)
                .isGiven("Change the system."));
    }

    @Test
    @DisplayName("docker.allow.system.changes=true consents without asking")
    void allowConsentsWithoutAsking() {
        System.setProperty("docker.allow.system.changes", "true");
        assertTrue(NEVER_ASKED.isGiven("Change the system."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "", "yes please"})
    @DisplayName("any other value of docker.allow.system.changes refuses without asking")
    void otherAllowValuesRefuse(String value) {
        System.setProperty("docker.allow.system.changes", value);
        assertFalse(NEVER_ASKED.isGiven("Change the system."));
    }

    @Test
    @DisplayName("docker.auto.setup=true still means asking and never consents")
    void autoSetupTrueStillAsks() {
        System.setProperty("docker.auto.setup", "true");
        assertFalse(new SetupConsent(question -> null).isGiven("Change the system."));
        assertTrue(new SetupConsent(question -> "y").isGiven("Change the system."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "", "no"})
    @DisplayName("docker.auto.setup=false refuses, also against docker.allow.system.changes=true")
    void autoSetupFalseWins(String value) {
        System.setProperty("docker.auto.setup", value);
        System.setProperty("docker.allow.system.changes", "true");
        assertFalse(NEVER_ASKED.isGiven("Change the system."));
    }

    @Test
    @DisplayName("a refusal names the setting that allows, and the one that forbids when it is set")
    void refusalNamesTheSettings() {
        String refusal = SetupConsent.refusal("Problem.", "steps");
        assertTrue(refusal.contains("-Ddocker.allow.system.changes=true"), refusal);
        assertFalse(refusal.contains("docker.auto.setup"), refusal);

        System.setProperty("docker.auto.setup", "false");
        refusal = SetupConsent.refusal("Problem.", "steps");
        assertTrue(refusal.contains("remove -Ddocker.auto.setup=false"), refusal);
    }

    public static final class RedirectedConsole {
        public boolean isTerminal() {
            return false;
        }
    }

    public static final class InteractiveConsole {
        public boolean isTerminal() {
            return true;
        }
    }

    public static final class ConsoleBeforeJava22 {
    }

    @Test
    @DisplayName("a console over redirected streams is not asked")
    void redirectedConsoleIsNotAsked() {
        assertNull(SetupConsent.ask(RedirectedConsole.class, new RedirectedConsole(), console -> "y"));
        assertNull(SetupConsent.ask(InteractiveConsole.class, null, console -> "y"));
        assertEquals("y", SetupConsent.ask(InteractiveConsole.class, new InteractiveConsole(), console -> "y"));
        assertEquals("y", SetupConsent.ask(ConsoleBeforeJava22.class, new ConsoleBeforeJava22(), console -> "y"));
    }

    @Test
    @DisplayName("without a console, standard input is neither read nor taken as an answer")
    void standardInputIsNotAnAnswer() {
        InputStream original = System.in;
        InputStream piped = new ByteArrayInputStream("y\n".getBytes());
        System.setIn(piped);
        try {
            assertFalse(new SetupConsent().isGiven("Change the system."));
            assertEquals(2, piped.available());
        } catch (IOException e) {
            fail(e);
        } finally {
            System.setIn(original);
        }
    }
}
