package acceptance.jvm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import org.junit.jupiter.api.Test;

/** Packaged client identity and closed-client behavior. */
public final class JvmAcceptanceTest {
    /** Confirms that packaged identity survives close and native operations fail explicitly. */
    @Test
    void realPackagedIdentityAndClosedQueries() {
        Mxc client = Mxc.create();
        var runtime = client.runtimeInfo();
        try (client) {
            assertEquals("1.1.0", runtime.nativeVersion());
            client.availableBackends();
            client.platformSupport();
            client.telemetry().consentStatus();
            MxcDev.attach(client);
        }
        assertEquals(runtime, client.runtimeInfo());
        assertEquals(ErrorCode.CLOSED, assertThrows(MxcException.class, client::platformSupport).code());
        assertEquals(ErrorCode.CLOSED, assertThrows(MxcException.class, client::availableBackends).code());
        assertEquals(ErrorCode.CLOSED, assertThrows(MxcException.class, () -> MxcDev.attach(client)).code());
    }

}
