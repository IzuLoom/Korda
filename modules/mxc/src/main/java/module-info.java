/** The stable and explicitly selected Dev APIs for the Korda MXC SDK. */
module io.github.izuloom.korda.mxc {
    requires tools.jackson.core;
    requires static transitive org.jspecify;

    exports io.github.izuloom.korda.mxc;
    exports io.github.izuloom.korda.mxc.config;
    exports io.github.izuloom.korda.mxc.dev;
}
