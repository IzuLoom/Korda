package io.github.izuloom.korda.mxc;

/** Provides the greeting used by the MXC command-line example. */
public final class HelloWorld {
    private HelloWorld() {}

    /**
     * Returns the example greeting with its punctuation.
     *
     * @return {@code Hello, World!}
     */
    public static String greeting() {
        return "Hello, World!";
    }

    /**
     * Prints the greeting followed by a line ending to standard output.
     *
     * @param args unused command-line arguments
     */
    public static void main(String[] args) {
        System.out.println(greeting());
    }
}
