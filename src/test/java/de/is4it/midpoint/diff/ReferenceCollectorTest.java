/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.evolveum.midpoint.prism.PrismContext;
import com.evolveum.midpoint.schema.MidPointPrismContextFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The references pointing out of an object, with the types they name: the ones prism holds as references, and
 * the ones inside expressions, which a plain walk over the object never reaches.
 */
class ReferenceCollectorTest {

    private static final String NS = "http://midpoint.evolveum.com/xml/ns/public/common/common-3";
    private static final String OID = "77777777-0000-0000-0000-00000000eeee";
    private static final String LIBRARY = "77777777-0000-0000-0000-0000000000f1";
    private static final String ROLE = "77777777-0000-0000-0000-0000000000f2";
    private static final String ARCHETYPE = "77777777-0000-0000-0000-0000000000f3";

    private static PrismContext prismContext;

    @BeforeAll
    static void bootstrapPrism() throws Exception {
        prismContext = new MidPointPrismContextFactory().createInitializedPrismContext();
    }

    @Test
    void aReferenceCarriesTheTypeItNames() throws Exception {
        List<ReferenceCollector.Reference> references = ReferenceCollector.typedReferences(prismContext.parseObject(
                "<role xmlns=\"" + NS + "\" oid=\"" + OID + "\"><name>Help Desk</name>"
                        + "<assignment><targetRef oid=\"" + ARCHETYPE + "\" type=\"ArchetypeType\"/></assignment>"
                        + "<inducement><targetRef oid=\"" + ROLE + "\" type=\"RoleType\"/></inducement>"
                        + "<inducement><targetRef oid=\"" + OID + "\" type=\"RoleType\"/></inducement></role>"));

        assertEquals(2, references.size(), "the object's own OID is not a reference out of it: " + references);
        assertEquals("ArchetypeType", byOid(references, ARCHETYPE).typeName());
        assertEquals("assignment/targetRef", byOid(references, ARCHETYPE).path().replaceAll("\\[\\d+]", ""));
        assertEquals("RoleType", byOid(references, ROLE).typeName());
    }

    @Test
    void theLibraryAFunctionCallIsFoundInsideAnExpression() throws Exception {
        // The expression is a property value, a bean: prism's own walk stops at it.
        List<ReferenceCollector.Reference> references = ReferenceCollector.typedReferences(prismContext.parseObject(
                "<objectTemplate xmlns=\"" + NS + "\" oid=\"" + OID + "\"><name>Template</name>"
                        + "<mapping><expression><function><libraryRef oid=\"" + LIBRARY + "\"/>"
                        + "<name>fullName</name></function></expression>"
                        + "<target><path>fullName</path></target></mapping></objectTemplate>"));

        assertEquals(1, references.size(), references.toString());
        assertEquals(LIBRARY, references.get(0).oid());
        assertEquals("FunctionLibraryType", references.get(0).typeName(),
                "a libraryRef that names no type can only be a function library");
        assertTrue(references.get(0).path().startsWith("mapping"), references.get(0).path());
        assertTrue(ReferenceCollector.outboundOids(prismContext.parseObject(
                "<objectTemplate xmlns=\"" + NS + "\" oid=\"" + OID + "\"><name>Template</name>"
                        + "<mapping><expression><function><libraryRef oid=\"" + LIBRARY + "\"/>"
                        + "<name>fullName</name></function></expression>"
                        + "<target><path>fullName</path></target></mapping></objectTemplate>")).contains(LIBRARY),
                "and the deploy order follows it too");
    }

    private static ReferenceCollector.Reference byOid(List<ReferenceCollector.Reference> references, String oid) {
        return references.stream().filter(reference -> reference.oid().equals(oid)).findFirst().orElseThrow();
    }
}
