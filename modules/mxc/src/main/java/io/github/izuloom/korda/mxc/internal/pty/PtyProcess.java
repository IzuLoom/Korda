package io.github.izuloom.korda.mxc.internal.pty;

import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.MxcOperation;
import io.github.izuloom.korda.mxc.MxcPtyProcess;
import io.github.izuloom.korda.mxc.PtySize;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.process.NativeLaunch;
import io.github.izuloom.korda.mxc.internal.process.ProcessOwner;

/** PTY control uses the same sandbox owner and the output-drain barrier. */
public final class PtyProcess extends ProcessOwner<MxcPtyProcess> implements MxcPtyProcess {
    public PtyProcess(ClientLifetime client, ClientOptions options, NativeLaunch launch) { super(client, options, launch); }
    @Override public void resize(PtySize size) throws InterruptedException {
        MxcOperation<PtySize> operation = resizeAsync(size);
        try { operation.await(); }
        catch (InterruptedException interrupted) { operation.cancel(); throw interrupted; }
    }
    @Override public MxcOperation<PtySize> resizeAsync(PtySize size) { return resizeOperation(size); }
    @Override public PtySize size() { return currentSize(); }
}
