/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.evolveum.midpoint.prism.Objectable;
import com.evolveum.midpoint.prism.PrismContext;
import com.evolveum.midpoint.prism.PrismObject;
import com.evolveum.midpoint.prism.path.ItemPath;
import com.evolveum.midpoint.schema.MidPointPrismContextFactory;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What pull takes out of a live object, and how an empty element in a file compares with a server value that
 * held only what was taken out.
 */
class ExclusionsTest {

    private static final String NS = "http://midpoint.evolveum.com/xml/ns/public/common/common-3";
    private static final String OID = "77777777-0000-0000-0000-00000000dddd";
    private static final String ASSIGNMENT_TARGET =
            "<targetRef oid=\"00000000-0000-0000-0000-000000000008\" type=\"RoleType\"/>";
    private static final String OPERATIONAL_ACTIVATION =
            "<activation><effectiveStatus>enabled</effectiveStatus></activation>";

    private static PrismContext prismContext;

    @BeforeAll
    static void bootstrapPrism() throws Exception {
        prismContext = new MidPointPrismContextFactory().createInitializedPrismContext();
    }

    @Test
    void aValueEmptiedByStrippingIsNotWrittenButIsKeptToCompareWith() throws Exception {
        Exclusions.Stripped stripped = Exclusions.strip(parse(role(OPERATIONAL_ACTIVATION)), ApplyRules.none());

        assertNull(stripped.object().findItem(ItemPath.create("activation")), "pull writes no empty element");
        assertNotNull(stripped.full().findItem(ItemPath.create("activation")));
    }

    @Test
    void anEmptyElementWhereTheServerHeldOnlyOperationalItemsIsLeftOutOfTheComparison() throws Exception {
        Exclusions.Stripped stripped = Exclusions.strip(parse(role(OPERATIONAL_ACTIVATION
                + "<assignment id=\"3\">" + ASSIGNMENT_TARGET + OPERATIONAL_ACTIVATION + "</assignment>")),
                ApplyRules.none());
        // No id in the file: the entry is paired by content once the empty element is left out.
        PrismObject<? extends Objectable> file = parse(role("<activation/><assignment>" + ASSIGNMENT_TARGET
                + "<activation/></assignment>"));

        PrismObject<? extends Objectable> compared = Exclusions.withoutHollow(file, stripped);

        assertNull(compared.findItem(ItemPath.create("activation")));
        assertNotNull(compared.findItem(ItemPath.create("assignment")), "the entry itself stays");
        ObjectSplitter.Split split = ObjectSplitter.split(stripped.object(), compared);
        assertTrue(split.conflicts().isEmpty(), split.conflicts().toString());
        assertTrue(split.drift().isEmpty(), split.drift().toString());
        assertTrue(!split.hasContent(), "nothing is left for the import file");
    }

    @Test
    void aValueTheServerHoldsEmptyIsContent() throws Exception {
        String task = "<task xmlns=\"" + NS + "\" oid=\"" + OID + "\"><name>Cleanup</name>"
                + "<activity><work><cleanup/></work></activity></task>";
        Exclusions.Stripped stripped = Exclusions.strip(parse(task), ApplyRules.none());
        ItemPath cleanup = ItemPath.create("activity", "work", "cleanup");

        assertNotNull(stripped.object().findItem(cleanup), "pull writes it");
        assertNotNull(Exclusions.withoutHollow(parse(task), stripped).findItem(cleanup), "and compares it");
    }

    @Test
    void anEmptyElementTheServerDoesNotHoldIsCompared() throws Exception {
        Exclusions.Stripped stripped = Exclusions.strip(parse(role("")), ApplyRules.none());

        PrismObject<? extends Objectable> compared =
                Exclusions.withoutHollow(parse(role("<activation/>")), stripped);

        assertNotNull(compared.findItem(ItemPath.create("activation")));
    }

    private static PrismObject<? extends Objectable> parse(String xml) throws Exception {
        return prismContext.parseObject(xml);
    }

    private static String role(String body) {
        return "<role xmlns=\"" + NS + "\" oid=\"" + OID + "\"><name>Hollow</name>" + body + "</role>";
    }
}
