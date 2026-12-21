package io.github.izuloom.korda.signalr.internal.binding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.HubValue;
import java.math.BigInteger;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Exercises exact key identity, diagnostics and validation at the public API boundary. */
final class ValueBoundaryTest {

    /** Ensures map implementations cannot override the object field comparison rules. */
    @Test
    void objectFieldsRejectDuplicateSpellingsButPreserveCaseAndExplicitNull() {
        Map<String, HubValue> fields = new IdentityHashMap<>();
        fields.put("name", HubValue.Null.INSTANCE);
        fields.put("Name", new HubValue.Text("ok"));
        HubValue.ObjectValue object = new HubValue.ObjectValue(fields);
        assertEquals(HubValue.Null.INSTANCE, object.fields().get("name"));
        assertEquals(new HubValue.Text("ok"), object.fields().get("Name"));
        assertNull(object.fields().get("missing"));

        fields.put(new String("name"), new HubValue.Text("shadow"));
        assertThrows(IllegalArgumentException.class, () -> new HubValue.ObjectValue(fields));
        fields.put("later", null);
        assertThrows(NullPointerException.class, () -> new HubValue.ObjectValue(fields));
    }

    /** Requires an unambiguous claim set before any policy can inspect the identity. */
    @Test
    void claimsRejectDuplicateSpellingsInsteadOfChoosingOneValueList() {
        Map<String, List<String>> claims = new IdentityHashMap<>();
        claims.put("role", List.of("reader"));
        claims.put(new String("role"), List.of("writer"));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "issuer", "", "subject", Optional.empty(), claims, Optional.empty()));
        claims.put("later", null);
        assertThrows(NullPointerException.class, () -> new HubIdentity(
                true, "issuer", "", "subject", Optional.empty(), claims, Optional.empty()));
    }

    /** Verifies exact host identity strings independent of the stricter routing user ID rules. */
    @Test
    void preservesOwnerFieldsAndChecksUserRoutingKeys() {
        HubIdentity owner = new HubIdentity(
                true, "iss\n", "ten\tant", "sub\u0085", Optional.empty(), Map.of(), Optional.empty());
        assertEquals("iss\n", owner.issuer());
        assertEquals("ten\tant", owner.tenant());
        assertEquals("sub\u0085", owner.subject());
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "iss", "\uD800", "sub", Optional.empty(), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "iss", "", "sub\uDC00", Optional.empty(), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "iss", "", "sub", Optional.of("bad\n"), Map.of(), Optional.empty()));
    }

    /** Checks that only user and group names impose the control and UTF-8 length restrictions. */
    @Test
    void treatsConnectionIdsAsOpaqueNonemptyScalarStrings() {
        String id = "\t" + "x".repeat(256);
        HubAudience selected = new HubAudience(HubAudience.Kind.CONNECTIONS, Set.of(id), Set.of("\u0085"));
        assertEquals(Set.of(id), selected.ids());
        assertEquals(Set.of("\u0085"), selected.excludedConnectionIds());
        for (String invalid : List.of("", "\uD800")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new HubAudience(HubAudience.Kind.CONNECTIONS, Set.of(invalid), Set.of()));
            assertThrows(IllegalArgumentException.class,
                    () -> new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of(invalid)));
        }
        for (HubAudience.Kind kind : List.of(HubAudience.Kind.GROUPS, HubAudience.Kind.USERS)) {
            assertThrows(IllegalArgumentException.class, () -> new HubAudience(kind, Set.of("\t"), Set.of()));
            assertThrows(IllegalArgumentException.class,
                    () -> new HubAudience(kind, Set.of("x".repeat(257)), Set.of()));
        }
    }

    /** Checks that codec failures expose no nested decoder diagnostics, including invalid input bytes. */
    @Test
    void malformedBase64AndOutOfRangeIntegersDoNotRetainDecoderFailures() {
        IllegalArgumentException base64 = assertThrows(IllegalArgumentException.class,
                () -> HubCodecs.binary().decode(new HubValue.Text("AA!A")));
        assertNull(base64.getCause());
        HubValue.Int oversized = new HubValue.Int(BigInteger.ONE.shiftLeft(63));
        assertNull(assertThrows(IllegalArgumentException.class, () -> HubCodecs.int32().decode(oversized)).getCause());
        assertNull(assertThrows(IllegalArgumentException.class, () -> HubCodecs.int64().decode(oversized)).getCause());
    }

    /** Verifies a matching owner cannot make the default policy accept a malformed endpoint path. */
    @Test
    void defaultRefreshChecksPathSyntaxAfterRequiredArguments() {
        HubAccess access = new HubAccess() {
            /**
             * Allows fixture connections.
             *
             * @param path endpoint path
             * @param identity verified identity
             * @return true for this fixture
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return true;
            }

            /**
             * Denies all invocations in this refresh-only fixture.
             *
             * @param call invocation context
             * @param target registered target
             * @return false for this fixture
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return false;
            }
        };
        HubIdentity owner = new HubIdentity(
                true, "issuer", "", "subject", Optional.empty(), Map.of(), Optional.empty());
        assertTrue(access.allowRefresh("/chat", owner, owner));
        assertThrows(NullPointerException.class, () -> access.allowRefresh("", owner, null));
        for (String path : List.of("", "chat", "/chat/", "/chat\uD800")) {
            assertThrows(IllegalArgumentException.class, () -> access.allowRefresh(path, owner, owner));
        }
    }
}
