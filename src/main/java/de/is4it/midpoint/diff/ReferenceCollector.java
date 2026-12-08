/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import javax.xml.namespace.QName;

import com.evolveum.midpoint.prism.Item;
import com.evolveum.midpoint.prism.ItemDefinition;
import com.evolveum.midpoint.prism.Itemable;
import com.evolveum.midpoint.prism.Containerable;
import com.evolveum.midpoint.prism.JaxbVisitable;
import com.evolveum.midpoint.prism.JaxbVisitor;
import com.evolveum.midpoint.prism.PrismContainerValue;
import com.evolveum.midpoint.prism.PrismObject;
import com.evolveum.midpoint.prism.PrismPropertyValue;
import com.evolveum.midpoint.prism.PrismReferenceValue;
import com.evolveum.midpoint.prism.PrismValue;
import com.evolveum.midpoint.prism.Referencable;
import com.evolveum.midpoint.prism.Visitable;
import com.evolveum.midpoint.prism.Visitor;
import com.evolveum.midpoint.xml.ns._public.common.common_3.FunctionExpressionEvaluatorType;
import com.evolveum.midpoint.xml.ns._public.common.common_3.FunctionLibraryType;

/**
 * Collects every outbound reference OID from a parsed object — the raw material for the {@code deploy}
 * dependency graph. Walks the whole object subtree with a prism {@link Visitor} and picks up each
 * {@link PrismReferenceValue} that carries an OID (this is the same idiom midPoint's own
 * {@code ModelImplUtils.resolveReferences} uses). The object's own OID is dropped, so a self-reference
 * never produces a self-edge.
 *
 * <p>References midPoint maintains itself — {@code roleMembershipRef}, {@code archetypeRef}, anything under
 * {@code metadata} — are left out: they are never deployed, and an object exported with them pointed at
 * every role it had been given, ordering the deploy after them and reporting cycles that were not there.
 */
final class ReferenceCollector {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ReferenceCollector.class);

    private ReferenceCollector() {
    }

    /**
     * The OIDs of all references pointing out of {@code object}, minus the object's own OID — those inside
     * expressions included, so that an object is deployed after the function library it calls.
     */
    static Set<String> outboundOids(PrismObject<?> object) {
        Set<String> oids = new LinkedHashSet<>();
        for (Reference reference : typedReferences(object)) {
            oids.add(reference.oid());
        }
        return oids;
    }

    /**
     * A reference out of an object.
     *
     * @param oid  the OID it points to
     * @param type the type it says its target has ({@code RoleType}), or {@code null} when it says none
     * @param path where it stands, for messages: the item path, down to the property holding the bean it was
     *             found in
     */
    record Reference(String oid, QName type, String path) {

        /** The target's type by its local name, or {@code null}. */
        String typeName() {
            return (type != null) ? type.getLocalPart() : null;
        }
    }

    /**
     * Every reference pointing out of {@code object} with the type it names, minus the object's own OID and
     * the references midPoint maintains itself.
     *
     * <p>Unlike a plain prism walk this also looks inside the beans that are property values: an expression is
     * one, so the library a {@code <function>} evaluator calls ({@code libraryRef}) and a reference a script's
     * variable names are found here and nowhere else. Such a reference often names no type; a
     * {@code libraryRef} can only be a function library, and is given that type.
     */
    static List<Reference> typedReferences(PrismObject<?> object) {
        Walk walk = new Walk(object);
        object.accept(walk);
        List<Reference> references = new ArrayList<>();
        for (Reference reference : walk.found) {
            if (!reference.oid().equals(object.getOid()) && !references.contains(reference)) {
                references.add(reference);
            }
        }
        return references;
    }

    /** The walk over prism values and, inside property values, over the beans they hold. */
    @SuppressWarnings({"rawtypes"}) // prism's accept() takes a raw Visitor, as midPoint uses it
    private static final class Walk implements Visitor, JaxbVisitor {
        final List<Reference> found = new ArrayList<>();
        private final PrismObject<?> root;
        private String path = "";

        Walk(PrismObject<?> root) {
            this.root = root;
        }

        @Override
        public void visit(Visitable visitable) {
            if (visitable instanceof PrismReferenceValue reference) {
                if (reference.getOid() != null && !isOperational(reference)) {
                    found.add(new Reference(reference.getOid(), reference.getTargetType(), pathOf(reference)));
                }
            } else if (visitable instanceof PrismPropertyValue<?> property && !property.isRaw()
                    && property.getRealValue() instanceof JaxbVisitable bean && !isOperational(property)) {
                String outer = path;
                path = pathOf(property);
                bean.accept(this);
                path = outer;
            }
        }

        @Override
        public void visit(JaxbVisitable visitable) {
            // Called for a bean before its children, which its own accept() then walks. A reference a bean
            // holds is not among those children — a reference bean is not visitable — so it is read off the
            // bean's getters here. A container bean is walked as prism values instead, references included.
            if (!(visitable instanceof Containerable)) {
                for (Method getter : visitable.getClass().getMethods()) {
                    if (getter.getParameterCount() != 0 || !getter.getName().startsWith("get")
                            || !Referencable.class.isAssignableFrom(getter.getReturnType())) {
                        continue;
                    }
                    try {
                        Referencable reference = (Referencable) getter.invoke(visitable);
                        if (reference != null && reference.getOid() != null) {
                            QName type = reference.getType();
                            if (type == null && visitable instanceof FunctionExpressionEvaluatorType
                                    && getter.getName().equals("getLibraryRef")) {
                                type = FunctionLibraryType.COMPLEX_TYPE; // nothing else can be called there
                            }
                            found.add(new Reference(reference.getOid(), type, path));
                        }
                    } catch (ReflectiveOperationException e) {
                        LOG.debug("cannot read {} of a {}: {}", getter.getName(),
                                visitable.getClass().getSimpleName(), e.toString());
                    }
                }
            }
            JaxbVisitable.visitPrismStructure(visitable, this);
        }

        private String pathOf(PrismValue value) {
            return (value.getParent() instanceof Item<?, ?> item) ? PathText.of(item.getPath(), root) : "";
        }
    }

    /** Whether {@code value} lies in an operational item, at any depth. */
    private static boolean isOperational(PrismValue value) {
        Itemable parent = value.getParent();
        while (parent instanceof Item<?, ?> item) {
            ItemDefinition<?> definition = item.getDefinition();
            if (definition != null && definition.isOperational()) {
                return true;
            }
            PrismContainerValue<?> owner = item.getParent();
            if (owner == null) {
                return false;
            }
            parent = owner.getParent();
        }
        return false;
    }
}
