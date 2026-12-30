package io.github.intisy.docker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
public class HeldProcessTest {

    private final List<String> events = new ArrayList<>();

    private final class RecordingProcess extends Process {
        @Override
        public OutputStream getOutputStream() {
            return new ByteArrayOutputStream() {
                @Override
                public void close() {
                    events.add("input closed");
                }
            };
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public int waitFor() {
            return 0;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) {
            events.add("waited");
            return false;
        }

        @Override
        public int exitValue() {
            return 0;
        }

        @Override
        public void destroy() {
            events.add("destroyed");
        }
    }

    @Test
    @DisplayName("the command gets the chance to end by itself, then it is destroyed")
    void endsInOrder() throws Exception {
        HeldProcess.start(command -> new RecordingProcess(), "anything").end();

        assertEquals(Arrays.asList("input closed", "waited", "destroyed"), events);
    }
}
