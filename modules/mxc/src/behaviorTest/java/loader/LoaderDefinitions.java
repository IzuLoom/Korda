package acceptance.loader;

import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** JVM-only defining-classloader mechanism test; not a Native Image capability. */
public final class LoaderDefinitions {
    /** Prevents construction of the standalone class loader isolation fixture. */
    private LoaderDefinitions() {}

    /**
     * Races one independent class definition against its peer and verifies runtime reuse or the expected
     * refusal.
     */
    private static boolean load(URLClassLoader definition, CyclicBarrier barrier) throws Exception {
        Class<?> mxc = Class.forName("io.github.izuloom.korda.mxc.Mxc", true, definition);
        var create = mxc.getMethod("create");
        barrier.await(30, TimeUnit.SECONDS);
        try (AutoCloseable client = (AutoCloseable) create.invoke(null);
             AutoCloseable reused = (AutoCloseable) create.invoke(null)) {
            var runtimeInfo = mxc.getMethod("runtimeInfo");
            if (!runtimeInfo.invoke(client).equals(runtimeInfo.invoke(reused)))
                throw new AssertionError("Same SDK definition did not reuse its verified cohort");
            return true;
        } catch (InvocationTargetException expected) {
            Object cause = expected.getCause();
            if (!cause.getClass().getName().equals("io.github.izuloom.korda.mxc.MxcException")
                    || !cause.getClass().getMethod("code").invoke(cause).toString().equals("RUNTIME_MISMATCH"))
                throw new AssertionError("Wrong classloader conflict", expected);
            return false;
        }
    }

    /** Exercises two isolated class loaders against the same packaged native runtime. */
    public static void main(String[] arguments) throws Exception {
        URL[] urls = new URL[arguments.length];
        for (int index = 0; index < arguments.length; index++) urls[index] = Path.of(arguments[index]).toUri().toURL();
        CyclicBarrier start = new CyclicBarrier(2);
        try (var first = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
             var second = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
             var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> load(first, start));
            var two = pool.submit(() -> load(second, start));
            if (one.get(60, TimeUnit.SECONDS).equals(two.get(60, TimeUnit.SECONDS)))
                throw new AssertionError("Expected exactly one process-wide defining class loader");
        }
        System.out.println("DEFINING CLASSLOADER CLAIM PASSED");
    }
}
