package acceptance.linux;

import static org.junit.jupiter.api.Assertions.assertEquals;

import acceptance.parity.ParityMain;
import org.junit.jupiter.api.Test;

/** JUnit execution of the same deterministic corpus used by the image consumer. */
public final class ParityTest {
    /** Exercises the real runtime and the selected platform backend through the parity corpus. */
    @Test
    void realEngineAndBackendCorpus() throws Exception {
        int status = ParityMain.run(new String[] { System.getProperty("mxc.parity.output"),
                System.getProperty("mxc.parity.workload"), System.getProperty("mxc.parity.backend"),
                System.getProperty("mxc.parity.runtime") });
        if (status == 2) throw new BaselineUnavailable("Real SDK baseline failed; the driver must check the independent native control and host probe");
        assertEquals(0, status);
    }

    /** Marks a backend baseline that cannot execute in the current test environment. */
    static final class BaselineUnavailable extends AssertionError {
        private static final long serialVersionUID = 1L;
        /** Retains the explanation of a missing runtime baseline. */
        BaselineUnavailable(String message) { super(message); }
    }
}
