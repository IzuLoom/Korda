package io.github.izuloom.korda.mxc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class HelloWorldTest {
    @Test
    void returnsTheDocumentedGreeting() {
        assertEquals("Hello, World!", HelloWorld.greeting());
    }
}
