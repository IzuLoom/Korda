package io.github.izuloom.korda.mxc.internal.lifetime;

/** Exact SDK ownership counters for controlled verification and C07 resource measurements. */
public final class ResourceCounters {
    /**
     * Live and peak metrics for native handles, descriptor and thread ownership, queries and retained
     * buffers.
     */
    private static final Metric HANDLES = new Metric(), DESCRIPTORS = new Metric(), CONTROL = new Metric(), IO = new Metric(),
            QUERIES = new Metric(), QUEUED = new Metric(), BUFFERS = new Metric(), CAPTURE = new Metric();
    private static long handlesAcquired, handlesReleased, descriptorsAcquired, descriptorsReleased;
    /** Prevents construction of the shared resource accounting utility. */
    private ResourceCounters() {}

    /** Captures a consistent snapshot of live, peak and cumulative ownership counters. */
    public static synchronized Snapshot snapshot() {
        return new Snapshot(HANDLES.current, HANDLES.peak, handlesAcquired, handlesReleased,
                DESCRIPTORS.current, DESCRIPTORS.peak, descriptorsAcquired, descriptorsReleased,
                CONTROL.current, CONTROL.peak, IO.current, IO.peak, QUERIES.current, QUERIES.peak,
                QUEUED.current, QUEUED.peak, BUFFERS.current, BUFFERS.peak, CAPTURE.current, CAPTURE.peak);
    }
    /** Records a newly owned native sandbox and updates its cumulative count. */
    public static synchronized void handleAcquired() { HANDLES.change(1); handlesAcquired++; }
    /** Records a confirmed native sandbox release and updates its cumulative count. */
    public static synchronized void handleReleased() { HANDLES.change(-1); handlesReleased++; }
    /** Records a newly owned stream or wakeup descriptor and updates its cumulative count. */
    public static synchronized void descriptorAcquired() { DESCRIPTORS.change(1); descriptorsAcquired++; }
    /** Records a confirmed stream or wakeup descriptor release and updates its cumulative count. */
    public static synchronized void descriptorReleased() { DESCRIPTORS.change(-1); descriptorsReleased++; }
    /** Accounts for a started native control owner. */
    public static synchronized void controlOwnerStarted() { CONTROL.change(1); }
    /** Accounts for a finished native control owner. */
    public static synchronized void controlOwnerFinished() { CONTROL.change(-1); }
    /** Accounts for a started stream IO owner. */
    public static synchronized void ioOwnerStarted() { IO.change(1); }
    /** Accounts for a finished stream IO owner. */
    public static synchronized void ioOwnerFinished() { IO.change(-1); }
    /** Accounts for a newly registered native query lease. */
    public static synchronized void queryAcquired() { QUERIES.change(1); }
    /** Accounts for a released native query lease. */
    public static synchronized void queryReleased() { QUERIES.change(-1); }
    /** Applies a signed change in the number of queued stream bytes. */
    public static synchronized void queuedBytes(long delta) { QUEUED.change(delta); }
    /** Applies a signed change in bytes allocated to endpoint buffers. */
    public static synchronized void endpointBufferBytes(long delta) { BUFFERS.change(delta); }
    /** Applies a signed change in bytes retained by bounded capture. */
    public static synchronized void captureBytes(long delta) { CAPTURE.change(delta); }

    /** Capture bytes count retained SDK payload, not copies already transferred into consumer values. */
    public record Snapshot(long liveHandles, long peakHandles, long handlesAcquired, long handlesReleased,
                           long liveDescriptors, long peakDescriptors, long descriptorsAcquired, long descriptorsReleased,
                           long controlOwners, long peakControlOwners, long ioOwners, long peakIoOwners,
                           long queryLeases, long peakQueryLeases, long queuedBytes, long peakQueuedBytes,
                           long endpointBufferBytes, long peakEndpointBufferBytes, long captureBytes, long peakCaptureBytes) {}
    /** Holds the live count and high water mark for a resource while its caller holds the counter lock. */
    private static final class Metric {
        long current, peak;
        /** Applies a checked signed delta and updates the high water mark. */
        void change(long delta) {
            long next = Math.addExact(current, delta);
            if (next < 0) throw new IllegalStateException("MXC resource accounting underflow");
            current = next;
            peak = Math.max(peak, next);
        }
    }
}
