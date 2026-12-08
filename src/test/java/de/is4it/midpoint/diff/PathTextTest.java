/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import javax.xml.namespace.QName;

import org.junit.jupiter.api.Test;

import com.evolveum.midpoint.prism.path.ItemPath;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The path text midgie prints, which must read the same whichever midPoint line it was built against. */
class PathTextTest {

    private static final String NS = "http://midpoint.evolveum.com/xml/ns/public/common/common-3";

    @Test
    void aContainerIdFollowsItsItemsName() {
        // prism 4.11 renders this path the same; prism 4.10 renders objectDetailsPage/5/panel/9/description.
        ItemPath path = ItemPath.create(new QName(NS, "adminGuiConfiguration"), new QName(NS, "objectDetails"),
                new QName(NS, "objectDetailsPage"), 5L, new QName(NS, "panel"), 9L, new QName(NS, "description"));

        assertEquals("adminGuiConfiguration/objectDetails/objectDetailsPage[5]/panel[9]/description",
                PathText.of(path));
        assertEquals("assignment[3]", PathText.of(ItemPath.create(new QName(NS, "assignment"), 3L)));
        assertEquals("[3]/targetRef", PathText.of(ItemPath.create(3L, new QName(NS, "targetRef"))),
                "a path that starts at a container value starts with its id");
    }

    @Test
    void aListEntryIsNamedByItsKeyWhereTheObjectHoldsOne() throws Exception {
        com.evolveum.midpoint.prism.PrismContext prismContext =
                new com.evolveum.midpoint.schema.MidPointPrismContextFactory().createInitializedPrismContext();
        com.evolveum.midpoint.prism.PrismObject<?> live = prismContext.parseObject(
                "<systemConfiguration xmlns=\"" + NS + "\" oid=\"00000000-0000-0000-0000-000000000001\">"
                + "<name>SystemConfiguration</name><logging>"
                + "<classLogger id=\"8\"><level>DEBUG</level><package>org.example.mail</package></classLogger>"
                + "<classLogger id=\"9\"><level>DEBUG</level><package>a/b[c]</package></classLogger>"
                + "</logging></systemConfiguration>");
        QName logging = new QName(NS, "logging");
        QName classLogger = new QName(NS, "classLogger");
        QName level = new QName(NS, "level");

        assertEquals("logging/classLogger[package=org.example.mail]/level",
                PathText.of(ItemPath.create(logging, classLogger, 8L, level), live));
        assertEquals("logging/classLogger[9]/level", PathText.of(ItemPath.create(logging, classLogger, 9L, level), live),
                "a key that holds a slash or a bracket would no longer split into segments: the number stays");
        assertEquals("logging/classLogger[7]/level", PathText.of(ItemPath.create(logging, classLogger, 7L, level), live),
                "an entry the object does not hold keeps its number");
        assertEquals("logging/classLogger[8]/level", PathText.of(ItemPath.create(logging, classLogger, 8L, level), null));

        com.evolveum.midpoint.prism.PrismObject<?> gui = prismContext.parseObject(
                "<systemConfiguration xmlns=\"" + NS + "\" oid=\"00000000-0000-0000-0000-000000000001\">"
                + "<name>SystemConfiguration</name><adminGuiConfiguration><objectDetails>"
                + "<objectDetailsPage id=\"84\"><type>UserType</type><panel id=\"284\"><identifier>basic</identifier>"
                + "</panel></objectDetailsPage></objectDetails></adminGuiConfiguration></systemConfiguration>");
        assertEquals("adminGuiConfiguration/objectDetails/objectDetailsPage[type=UserType]/panel[identifier=basic]"
                + "/displayOrder", PathText.of(ItemPath.create(new QName(NS, "adminGuiConfiguration"),
                        new QName(NS, "objectDetails"), new QName(NS, "objectDetailsPage"), 84L, new QName(NS, "panel"),
                        284L, new QName(NS, "displayOrder")), gui), "a type is named without its namespace");

        // The change summary of a deploy names it the same way.
        com.evolveum.midpoint.prism.PrismObject<?> desired = prismContext.parseObject(
                "<systemConfiguration xmlns=\"" + NS + "\" oid=\"00000000-0000-0000-0000-000000000001\">"
                + "<name>SystemConfiguration</name><logging>"
                + "<classLogger><level>INFO</level><package>org.example.mail</package></classLogger>"
                + "</logging></systemConfiguration>");
        DiffEngine.DiffResult result = new DiffEngine(prismContext).diff(desired, live,
                DiffEngine.EquivalencePlan.auto(), DiffEngine.Scope.PRESENT,
                DiffEngine.MultiValueStrategy.of(true, java.util.List.of()), DiffEngine.SmartReferenceCheck.NEVER);
        assertEquals("replace logging/classLogger[package=org.example.mail]/level",
                DeltaOutput.toSummary(result.delta(), live));
    }

    @Test
    void aPathWithoutIdsIsItsNames() {
        assertEquals("activation/administrativeStatus",
                PathText.of(ItemPath.create(new QName(NS, "activation"), new QName(NS, "administrativeStatus"))));
        assertEquals("", PathText.of(ItemPath.EMPTY_PATH));
    }
}
