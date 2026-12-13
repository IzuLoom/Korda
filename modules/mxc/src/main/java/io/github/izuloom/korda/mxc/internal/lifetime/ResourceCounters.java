package io.github.izuloom.korda.mxc.internal.lifetime;

/** Exact SDK ownership counters for controlled verification and C07 resource measurements. */
public final class ResourceCounters {
    private static final Metric HANDLES = new Metric(), DESCRIPTORS = new Metric(), CONTROL = new Metric(), IO = new Metric(),
            QUERIES = new Metric(), QUEUED = new Metric(), BUFFERS = new Metric(), CAPTURE = new Metric();
    private static long handlesAcquired, handlesReleased, descriptorsAcquired, descriptorsReleased;
    private ResourceCounters() {}

    public static synchronized Snapshot snapshot() {
        return new Snapshot(HANDLES.current, HANDLES.peak, handlesAcquired, handlesReleased,
                DESCRIPTORS.current, DESCRIPTORS.peak, descriptorsAcquired, descriptorsReleased,
                CONTROL.current, CONTROL.peak, IO.current, IO.peak, QUERIES.current, QUERIES.peak,
                QUEUED.current, QUEUED.peak, BUFFERS.current, BUFFERS.peak, CAPTURE.current, CAPTURE.peak);
    }
    public static synchronized void handleAcquired() { HANDLES.change(1); handlesAcquired++; }
    public static synchronized void handleReleased() { HANDLES.change(-1); handlesReleased++; }
    public static synchronized void descriptorAcquired() { DESCRIPTORS.change(1); descriptorsAcquired++; }
    public static synchronized void descriptorReleased() { DESCRIPTORS.change(-1); descriptorsReleased++; }
    public static synchronized void controlOwnerStarted() { CONTROL.change(1); }
    public static synchronized void controlOwnerFinished() { CONTROL.change(-1); }
    public static synchronized void ioOwnerStarted() { IO.change(1); }
    public static synchronized void ioOwnerFinished() { IO.change(-1); }
    public static synchronized void queryAcquired() { QUERIES.change(1); }
    public static synchronized void queryReleased() { QUERIES.change(-1); }
    public static synchronized void queuedBytes(long delta) { QUEUED.change(delta); }
    public static synchronized void endpointBufferBytes(long delta) { BUFFERS.change(delta); }
    public static synchronized void captureBytes(long delta) { CAPTURE.change(delta); }

    /** Capture bytes count retained SDK payload, not copies already transferred into consumer values. */
    public record Snapshot(long liveHandles, long peakHandles, long handlesAcquired, long handlesReleased,
                           long liveDescriptors, long peakDescriptors, long descriptorsAcquired, long descriptorsReleased,
                           long controlOwners, long peakControlOwners, long ioOwners, long peakIoOwners,
                           long queryLeases, long peakQueryLeases, long queuedBytes, long peakQueuedBytes,
                           long endpointBufferBytes, long peakEndpointBufferBytes, long captureBytes, long peakCaptureBytes) {}
    private static final class Metric {
        long current, peak;
        void change(long delta) {
            long next = Math.addExact(current, delta);
            if (next < 0) throw new IllegalStateException("MXC resource accounting underflow");
            current = next;
            peak = Math.max(peak, next);
        }
    }
}
