/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import com.evolveum.midpoint.prism.Item;
import com.evolveum.midpoint.prism.PrismContainer;
import com.evolveum.midpoint.prism.PrismContainerValue;
import com.evolveum.midpoint.prism.PrismObject;
import com.evolveum.midpoint.prism.path.ItemPath;
import com.evolveum.midpoint.prism.path.ItemPathSegment;

/**
 * An item path as midgie prints it: {@code mapping[4]/lifecycleState}, a container id in brackets after its
 * item's name.
 *
 * <p>That is the form prism's {@code ItemPath.toString()} writes since midPoint 4.11; up to 4.10 it wrote the id
 * as a segment of its own, {@code mapping/4/lifecycleState}. midgie renders paths itself so that the text
 * reaching the operator, the {@code summary} format and {@link ApplyRules#modeOf(String)} does not depend on the
 * midPoint line midgie was built against.
 */
final class PathText {

    private PathText() {
    }

    /**
     * {@code path}, a path into {@code object}, with each list entry named by its natural key where it has
     * one — {@code logging/classLogger[package=org.example]/level} — rather than by its container id, which
     * is a number the server gave it and says nothing to a reader. An entry without a key, or one
     * {@code object} does not hold, keeps its number; so does every entry when {@code object} is {@code null}.
     * A key never holds a {@code /} or a bracket, so the text still splits into its segments
     * ({@link ApplyRules#modeOf(String)}).
     */
    static String of(ItemPath path, PrismObject<?> object) {
        if (object == null) {
            return of(path);
        }
        StringBuilder text = new StringBuilder();
        PrismContainerValue<?> at = object.getValue();
        Item<?, ?> item = null;
        for (Object segment : path.getSegments()) {
            if (ItemPath.isId(segment)) {
                Long id = ItemPath.toIdOrNull(segment);
                PrismContainerValue<?> entry = (id != null && item instanceof PrismContainer<?> container)
                        ? ContainerIds.byId(container, id) : null;
                String key = (entry != null) ? NaturalKeys.keyOf((PrismContainer<?>) item, entry) : null;
                text.append((key != null) ? "[" + key + "]"
                        : (id != null) ? "[" + id + "]" : ItemPathSegment.toString(segment));
                at = entry;
                item = null;
                continue;
            }
            if (!text.isEmpty()) {
                text.append('/');
            }
            text.append(ItemPathSegment.toString(segment));
            if (item instanceof PrismContainer<?> single && single.getValues().size() == 1) {
                at = single.getValues().get(0); // a step through a single-valued container
            } else if (item != null) {
                at = null;
            }
            item = (at != null && ItemPath.isName(segment))
                    ? at.findItem(com.evolveum.midpoint.prism.path.ItemName.fromQName(ItemPath.toName(segment)))
                    : null;
        }
        return text.toString();
    }

    static String of(ItemPath path) {
        StringBuilder text = new StringBuilder();
        for (Object segment : path.getSegments()) {
            if (ItemPath.isId(segment)) {
                // Bracketed here: up to 4.10, ItemPathSegment.toString prints a bare Long id as "4". An id
                // segment without a number, the wildcard, prints itself as [*].
                Long id = ItemPath.toIdOrNull(segment);
                text.append((id != null) ? "[" + id + "]" : ItemPathSegment.toString(segment));
            } else {
                if (!text.isEmpty()) {
                    text.append('/');
                }
                text.append(ItemPathSegment.toString(segment));
            }
        }
        return text.toString();
    }
}
