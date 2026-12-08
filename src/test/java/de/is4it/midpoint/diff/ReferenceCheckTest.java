/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.evolveum.midpoint.prism.PrismContext;
import com.evolveum.midpoint.schema.MidPointPrismContextFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which references of a run point nowhere: not at an object of the run, and not at one the server holds.
 */
class ReferenceCheckTest {

    private static final String NS = "http://midpoint.evolveum.com/xml/ns/public/common/common-3";
    private static final String HELP_DESK = "77777777-0000-0000-0000-0000000000a1";
    private static final String IN_RUN = "77777777-0000-0000-0000-0000000000a2";
    private static final String ON_SERVER = "77777777-0000-0000-0000-0000000000a3";
    private static final String NOWHERE = "77777777-0000-0000-0000-0000000000a4";
    private static final String UNTYPED = "77777777-0000-0000-0000-0000000000a5";

    private static PrismContext prismContext;

    @BeforeAll
    static void bootstrapPrism() throws Exception {
        prismContext = new MidPointPrismContextFactory().createInitializedPrismContext();
    }

    @Test
    void onlyAReferenceNeitherTheRunNorTheServerHoldsIsReported() throws Exception {
        List<DeployObject> units = units(
                role(HELP_DESK, "Help Desk", inducement(IN_RUN) + inducement(ON_SERVER) + inducement(NOWHERE)
                        + "<assignment><targetRef oid=\"" + UNTYPED + "\"/></assignment>"),
                role(IN_RUN, "Ticket Reader", ""));
        Map<String, Collection<String>> asked = new LinkedHashMap<>();

        List<ReferenceCheck.Dangling> dangling = ReferenceCheck.dangling(units, (type, oids) -> {
            asked.put(type, oids);
            return type.equals("RoleType") ? Map.of(ON_SERVER, "Mail User") : Map.of();
        });

        assertEquals(List.of(NOWHERE, UNTYPED), dangling.stream().map(d -> d.reference().oid()).toList());
        assertEquals("Help Desk", dangling.get(0).unit().name());
        assertTrue(dangling.get(0).reference().path().startsWith("inducement"), dangling.get(0).reference().path());
        assertEquals(List.of(ON_SERVER, NOWHERE), List.copyOf(asked.get("RoleType")),
                "the run's own objects are not asked about");
        assertEquals(List.of(UNTYPED), List.copyOf(asked.get("ObjectType")),
                "a reference that names no type is asked about as any object");
    }

    @Test
    void aTypeTheServerCannotBeAskedAboutIsNotReported() throws Exception {
        List<DeployObject> units = units(role(HELP_DESK, "Help Desk", inducement(NOWHERE)));

        List<ReferenceCheck.Dangling> dangling = ReferenceCheck.dangling(units, (type, oids) -> {
            throw new java.io.IOException("HTTP 404");
        });

        assertTrue(dangling.isEmpty(), "unknown is not missing: " + dangling);
    }

    private static List<DeployObject> units(String... objects) throws Exception {
        List<Fragment> fragments = new ArrayList<>();
        for (int i = 0; i < objects.length; i++) {
            fragments.add(Fragment.of(prismContext.parseObject(objects[i]), new File("object-" + i + ".xml")));
        }
        return DeployObject.group(fragments);
    }

    private static String inducement(String oid) {
        return "<inducement><targetRef oid=\"" + oid + "\" type=\"RoleType\"/></inducement>";
    }

    private static String role(String oid, String name, String body) {
        return "<role xmlns=\"" + NS + "\" oid=\"" + oid + "\"><name>" + name + "</name>" + body + "</role>";
    }
}
