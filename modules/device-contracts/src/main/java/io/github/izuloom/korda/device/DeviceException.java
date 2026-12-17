package io.github.izuloom.korda.device;

import java.io.NotSerializableException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.Objects;

/**
 * Runtime operational exception reporting an immutable sanitized {@link Problem}.
 *
 * <p>Uses only {@link Problem#code()} as the exception message, leaves the cause unset and rejects
 * Java object serialization.
 */
public final class DeviceException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Sanitized operational problem reported by this exception. */
    @SuppressWarnings("serial")
    private final Problem problem;

    /**
     * Constructs a runtime exception carrying exactly the supplied {@link Problem}.
     *
     * @param problem non-null sanitized operational problem
     * @throws NullPointerException if {@code problem} is null
     */
    public DeviceException(Problem problem) {
        super(Objects.requireNonNull(problem, "problem").code());
        this.problem = problem;
    }

    /**
     * Returns the immutable sanitized problem carried by this exception.
     *
     * @return non-null operational problem
     */
    public Problem problem() {
        return problem;
    }

    /**
     * Rejects Java serialization so operational exceptions never cross wire boundaries.
     *
     * @param out unused serialization stream
     * @throws NotSerializableException always thrown
     */
    private void writeObject(ObjectOutputStream out) throws NotSerializableException {
        throw new NotSerializableException(DeviceException.class.getName());
    }

    /**
     * Rejects Java deserialization so operational exceptions never cross wire boundaries.
     *
     * @param in unused deserialization stream
     * @throws NotSerializableException always thrown
     */
    private void readObject(ObjectInputStream in) throws NotSerializableException {
        throw new NotSerializableException(DeviceException.class.getName());
    }
}
