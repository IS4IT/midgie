/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.evolveum.midpoint.schema.constants.ObjectTypes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Finds the references of a run's objects that point nowhere: at an OID that is neither one of the run's own
 * objects nor an object on the server.
 *
 * <p>midPoint accepts such an object. What happens next depends on the reference: an inducement to a role that
 * is not there fails the recompute of everyone who has the role, a {@code libraryRef} fails the expression when
 * it first runs, an {@code archetypeRef} is dropped without a word. None of it shows at deploy time, so it is
 * said here, before anything is written.
 *
 * <p>One search per referenced type asks the server; a reference that names no type, or an abstract one, is
 * asked about as a plain object. A type the server cannot be asked about is left out rather than reported: the check exists to name
 * what is known to be missing.
 */
final class ReferenceCheck {

    private static final Logger LOG = LoggerFactory.getLogger(ReferenceCheck.class);

    /** The type a reference that names none is looked up as. */
    private static final String ANY_TYPE = "ObjectType";

    private ReferenceCheck() {
    }

    /**
     * A reference that points nowhere.
     *
     * @param unit      the object holding it
     * @param reference the reference
     */
    record Dangling(DeployObject unit, ReferenceCollector.Reference reference) {
    }

    /**
     * The references of {@code units} whose target is neither among {@code units} nor on the server, in the
     * order the objects and their references come.
     */
    static List<Dangling> dangling(List<DeployObject> units, OidComments.Lookup lookup) {
        Set<String> own = new LinkedHashSet<>();
        for (DeployObject unit : units) {
            if (unit.oid() != null && !unit.oid().isBlank()) {
                own.add(unit.oid());
            }
        }
        List<Dangling> beyond = new ArrayList<>();
        Map<String, Set<String>> byType = new LinkedHashMap<>();
        for (DeployObject unit : units) {
            Set<String> seen = new LinkedHashSet<>();
            for (Fragment fragment : unit.fragments()) {
                for (ReferenceCollector.Reference reference : ReferenceCollector.typedReferences(fragment.object())) {
                    if (own.contains(reference.oid()) || !seen.add(reference.oid())) {
                        continue;
                    }
                    beyond.add(new Dangling(unit, reference));
                    byType.computeIfAbsent(typeOf(reference), type -> new LinkedHashSet<>()).add(reference.oid());
                }
            }
        }
        Map<String, Set<String>> onServer = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : byType.entrySet()) {
            try {
                onServer.put(entry.getKey(), lookup.names(entry.getKey(), entry.getValue()).keySet());
            } catch (Exception e) {
                // Unknown rather than missing: an abstract type the server has no collection for, a type a
                // newer schema knows and this server does not, an account that may not search it.
                LOG.debug("reference check: cannot ask the server about {} ({}); its references are not judged",
                        entry.getKey(), e.toString());
            }
        }
        List<Dangling> dangling = new ArrayList<>();
        for (Dangling candidate : beyond) {
            Set<String> found = onServer.get(typeOf(candidate.reference()));
            if (found != null && !found.contains(candidate.reference().oid())) {
                dangling.add(candidate);
            }
        }
        return dangling;
    }

    /**
     * The type to ask the server about: the one the reference names, or any object when it names none or an
     * abstract one — a reference without a type takes its item's, which for an assignment's target is "anything
     * that can hold assignments", and no collection of that exists to search.
     */
    private static String typeOf(ReferenceCollector.Reference reference) {
        if (reference.type() == null) {
            return ANY_TYPE;
        }
        try {
            Class<?> clazz = ObjectTypes.getObjectTypeFromTypeQName(reference.type()).getClassDefinition();
            return (clazz == null || Modifier.isAbstract(clazz.getModifiers())) ? ANY_TYPE : reference.typeName();
        } catch (RuntimeException e) {
            return ANY_TYPE; // a type this schema does not know as an object type
        }
    }
}
