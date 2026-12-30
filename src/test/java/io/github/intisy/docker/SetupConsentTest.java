package io.github.intisy.docker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
public class SetupConsentTest {

    private String originalSetting;

    @BeforeEach
    void unsetProperty() {
        originalSetting = System.getProperty(SetupConsent.PROPERTY);
        System.clearProperty(SetupConsent.PROPERTY);
    }

    @AfterEach
    void restoreProperty() {
        if (originalSetting == null) {
            System.clearProperty(SetupConsent.PROPERTY);
        } else {
            System.setProperty(SetupConsent.PROPERTY, originalSetting);
        }
    }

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
    @DisplayName("docker.auto.setup=true consents without asking")
    void trueConsentsWithoutAsking() {
        System.setProperty(SetupConsent.PROPERTY, "true");
        AtomicInteger questions = new AtomicInteger();
        assertTrue(new SetupConsent(question -> {
            questions.incrementAndGet();
            return "n";
        }).isGiven("Change the system."));
        assertEquals(0, questions.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "", "yes please"})
    @DisplayName("any other value refuses without asking")
    void otherValuesRefuseWithoutAsking(String value) {
        System.setProperty(SetupConsent.PROPERTY, value);
        assertFalse(new SetupConsent(question -> fail("asked although the setting decides")).isGiven("Change the system."));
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
