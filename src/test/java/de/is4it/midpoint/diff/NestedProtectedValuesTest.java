/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.evolveum.midpoint.prism.Objectable;
import com.evolveum.midpoint.prism.PrismContext;
import com.evolveum.midpoint.prism.PrismObject;
import com.evolveum.midpoint.schema.MidPointPrismContextFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A secret inside a list entry the diff compares by content: an OIDC {@code client}, which has no natural key,
 * holding its {@code clientSecret}. A file without the secret — as {@code pull} writes every file — must not
 * replace the server's entry and lose the secret with it.
 */
class NestedProtectedValuesTest {

    private static final String NS = "http://midpoint.evolveum.com/xml/ns/public/common/common-3";
    private static final String T_NS = "http://prism.evolveum.com/xml/ns/public/types-3";
    private static final String OID = "00000000-0000-0000-0000-000000000120";

    private static PrismContext prismContext;

    @BeforeAll
    static void bootstrapPrism() throws Exception {
        prismContext = new MidPointPrismContextFactory().createInitializedPrismContext();
    }

    @Test
    void anEntryThatLacksOnlyTheSecretIsInSync() throws Exception {
        PrismObject<? extends Objectable> live = parse(policy(client("16", "midpoint", encrypted("QUFBQQ=="))));
        PrismObject<? extends Objectable> desired = parse(policy(client(null, "midpoint", "")));

        for (DiffEngine.Scope scope : DiffEngine.Scope.values()) {
            DiffEngine.DiffResult result = diff(desired, live, scope);

            assertTrue(result.delta().getModifications().isEmpty(),
                    scope + ": " + DeltaOutput.toSummary(result.delta()));
            assertNull(DiffEngine.protectedValueLost(result.delta(), live));
        }
        assertTrue(DiffEngine.liveOnlyValues(desired, live).isEmpty(),
                "the entry is the tree's, not one merge keeps beyond it");
    }

    @Test
    void anEntryThatChangedElsewhereIsRefusedRatherThanLoseTheSecret() throws Exception {
        PrismObject<? extends Objectable> live = parse(policy(client("16", "midpoint", encrypted("QUFBQQ=="))));
        PrismObject<? extends Objectable> desired = parse(policy(client(null, "midpoint2", "")));

        DiffEngine.DiffResult result = diff(desired, live, DiffEngine.Scope.PRESENT);
        String refusal = DiffEngine.protectedValueLost(result.delta(), live);

        assertNotNull(refusal, DeltaOutput.toSummary(result.delta()));
        assertTrue(refusal.contains("clientSecret") && refusal.contains("id=\"16\""), refusal);
    }

    @Test
    void anEntryWithItsContainerIdIsChangedInsideAndKeepsTheSecret() throws Exception {
        PrismObject<? extends Objectable> live = parse(policy(client("16", "midpoint", encrypted("QUFBQQ=="))));
        PrismObject<? extends Objectable> desired = parse(policy(client("16", "midpoint2", "")));

        DiffEngine.DiffResult result = diff(desired, live, DiffEngine.Scope.PRESENT);

        assertEquals("replace authentication/modules/oidc[10]/client[16]/clientId",
                DeltaOutput.toSummary(result.delta()).strip());
        assertNull(DiffEngine.protectedValueLost(result.delta(), live));
    }

    @Test
    void aSecretTheFileDeclaresIsNotSentAndIsReported() throws Exception {
        PrismObject<? extends Objectable> live = parse(policy(client("16", "midpoint", encrypted("QUFBQQ=="))));
        PrismObject<? extends Objectable> desired = parse(policy(client(null, "midpoint",
                "<clientSecret><t:clearValue xmlns:t=\"" + T_NS + "\">new secret</t:clearValue></clientSecret>")));

        DiffEngine.DiffResult result = diff(desired, live, DiffEngine.Scope.PRESENT);

        assertTrue(result.delta().getModifications().isEmpty(), DeltaOutput.toSummary(result.delta()));
        assertTrue(result.protectedSkippedPaths().stream().anyMatch(p -> p.endsWith("client/clientSecret")),
                result.protectedSkippedPaths().toString());
    }

    @Test
    void removingTheEntryOnPurposeTakesItsSecretAlong() throws Exception {
        PrismObject<? extends Objectable> live = parse(policy(client("16", "midpoint", encrypted("QUFBQQ=="))));
        PrismObject<? extends Objectable> desired = parse(policy(""));

        DiffEngine.DiffResult result = diff(desired, live, DiffEngine.Scope.FULL);

        assertTrue(DeltaOutput.removedValueCount(result.delta()) > 0, DeltaOutput.toSummary(result.delta()));
        assertNull(DiffEngine.protectedValueLost(result.delta(), live));
    }

    @Test
    void entriesThatDifferOnlyInTheirSecretsCannotBeToldApartAndAreRefused() throws Exception {
        PrismObject<? extends Objectable> live = parse(policy(client("16", "midpoint", encrypted("QUFBQQ=="))
                + client("17", "midpoint", encrypted("QkJCQg=="))));
        PrismObject<? extends Objectable> desired = parse(policy(client(null, "midpoint", "")));

        DiffEngine.DiffResult result = diff(desired, live, DiffEngine.Scope.PRESENT);

        assertTrue(result.keyPairingDeclined().stream().anyMatch(n -> n.contains("matches 2 entries")),
                result.keyPairingDeclined().toString());
        assertNotNull(DiffEngine.protectedValueLost(result.delta(), live), DeltaOutput.toSummary(result.delta()));
    }

    private static DiffEngine.DiffResult diff(PrismObject<? extends Objectable> desired,
            PrismObject<? extends Objectable> live, DiffEngine.Scope scope) throws Exception {
        return new DiffEngine(prismContext).diff(desired, live, DiffEngine.EquivalencePlan.auto(), scope,
                DiffEngine.MultiValueStrategy.replaceAll(), DiffEngine.SmartReferenceCheck.NEVER);
    }

    private static PrismObject<? extends Objectable> parse(String xml) throws Exception {
        return prismContext.parseObject(xml);
    }

    private static String policy(String clients) {
        return "<securityPolicy xmlns=\"" + NS + "\" oid=\"" + OID + "\"><name>Default Security Policy</name>"
                + "<authentication><modules><oidc id=\"10\"><identifier>keycloak</identifier>" + clients
                + "</oidc></modules></authentication></securityPolicy>";
    }

    private static String client(String id, String clientId, String secret) {
        return "<client" + ((id != null) ? " id=\"" + id + "\"" : "") + "><registrationId>keycloak</registrationId>"
                + "<clientId>" + clientId + "</clientId>" + secret
                + "<clientAuthenticationMethod>clientSecretBasic</clientAuthenticationMethod></client>";
    }

    /** A made-up ciphertext: what midPoint sends back, never a real one. */
    private static String encrypted(String cipherValue) {
        return "<clientSecret><t:encryptedData xmlns:t=\"" + T_NS + "\">"
                + "<t:encryptionMethod><t:algorithm>http://www.w3.org/2001/04/xmlenc#aes256-cbc</t:algorithm>"
                + "</t:encryptionMethod><t:keyInfo><t:keyName>FAKEKEY=</t:keyName></t:keyInfo>"
                + "<t:cipherData><t:cipherValue>" + cipherValue + "</t:cipherValue></t:cipherData>"
                + "</t:encryptedData></clientSecret>";
    }
}
