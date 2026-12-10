/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import javax.xml.namespace.QName;

import com.evolveum.midpoint.prism.Item;
import com.evolveum.midpoint.prism.ItemDefinition;
import com.evolveum.midpoint.prism.Objectable;
import com.evolveum.midpoint.prism.PrismContainer;
import com.evolveum.midpoint.prism.PrismContainerValue;
import com.evolveum.midpoint.prism.PrismObject;
import com.evolveum.midpoint.prism.equivalence.EquivalenceStrategy;
import com.evolveum.midpoint.prism.path.ItemPath;
import com.evolveum.midpoint.util.exception.SchemaException;

/**
 * Protected values inside list entries that the diff compares as whole values.
 *
 * <p>{@link DiffEngine} drops a change to a protected value — its ciphertext re-encrypts on every read, and
 * midPoint owns it — when the change is a delta on the protected item itself. That covers a protected item at
 * the top level, inside a single-valued container, and inside a list entry the diff pairs (by id or natural
 * key). It does not cover an entry of a list compared by content — an OIDC {@code client}, which has no natural
 * key, holding its {@code clientSecret}. A file without the secret, as {@code pull} writes every file, differs
 * from the server's entry as a whole, and the diff deleted the server's entry, secret included, and added the
 * file's without it.
 *
 * <p>So before the diff, each such entry is tried against the live entries of its list: with its protected
 * values set to those of the live entry, does it equal it? If exactly one, the desired copy takes those
 * protected values and the entry is in sync. If several, the pairing is ambiguous and the entry is left as a
 * change with a note; {@link DiffEngine#protectedValueLost} then refuses the change that would remove the
 * secret.
 *
 * <p>Protected values are found directly in the entry and through its single-valued containers. One inside a
 * list nested in the entry is not set; such an entry stays a change, and is refused the same way.
 */
final class NestedProtectedValues {

    private NestedProtectedValues() {
    }

    /**
     * The desired object to diff, the paths of protected values the file declared and the server's overruled,
     * and a note per ambiguous entry.
     */
    record Resolved(PrismObject<? extends Objectable> desired, List<String> skippedPaths, List<String> notes) {
    }

    static Resolved resolve(PrismObject<? extends Objectable> desired, PrismObject<? extends Objectable> live) {
        if (live == null || !holdsProtected(live.getValue())) {
            return new Resolved(desired, List.of(), List.of());
        }
        PrismObject<? extends Objectable> copy = desired.clone();
        Walk walk = new Walk();
        walk.walk(copy.getValue(), live.getValue(), ItemPath.EMPTY_PATH);
        return walk.changed ? new Resolved(copy, List.copyOf(walk.skipped), List.copyOf(walk.notes))
                : new Resolved(desired, List.of(), List.copyOf(walk.notes));
    }

    /** One walk over a desired copy: what it changed, and what it has to say. */
    private static final class Walk {

        private final List<String> skipped = new ArrayList<>();
        private final List<String> notes = new ArrayList<>();
        private boolean changed;

        private void walk(PrismContainerValue<?> desired, PrismContainerValue<?> live, ItemPath prefix) {
            for (Item<?, ?> item : desired.getItems()) {
                if (!(item instanceof PrismContainer<?> desiredContainer)) {
                    continue;
                }
                ItemDefinition<?> definition = desiredContainer.getDefinition();
                if (definition == null || definition.isOperational()) {
                    continue;
                }
                PrismContainer<?> liveContainer = containerAt(live, item.getElementName());
                if (liveContainer == null || liveContainer.getValues().isEmpty()) {
                    continue;
                }
                ItemPath path = prefix.append(item.getElementName());
                if (definition.isSingleValue()) {
                    for (PrismContainerValue<?> value : desiredContainer.getValues()) {
                        walk(value, liveContainer.getValues().get(0), path);
                    }
                    continue;
                }
                resolveEntries(desiredContainer, liveContainer, path);
            }
        }

        private void resolveEntries(PrismContainer<?> desired, PrismContainer<?> live, ItemPath path) {
            // A live entry named by a desired id is prism's pairing, not this one's to hand out.
            Set<PrismContainerValue<?>> taken = Collections.newSetFromMap(new IdentityHashMap<>());
            for (PrismContainerValue<?> value : desired.getValues()) {
                PrismContainerValue<?> byId = ContainerIds.byId(live, value.getId());
                if (byId != null) {
                    taken.add(byId);
                }
            }
            for (PrismContainerValue<?> value : desired.getValues()) {
                PrismContainerValue<?> paired = ContainerIds.byId(live, value.getId());
                if (paired == null) {
                    paired = NaturalKeys.match(live, value, null);
                }
                if (paired != null) {
                    walk(value, paired, path); // prism diffs inside it, and drops a protected delta there
                    continue;
                }
                List<PrismContainerValue<?>> candidates = new ArrayList<>();
                for (PrismContainerValue<?> liveValue : live.getValues()) {
                    if (taken.contains(liveValue) || !holdsProtected(liveValue) && !holdsProtected(value)) {
                        continue;
                    }
                    PrismContainerValue<?> trial = value.clone();
                    if (takeProtected(trial, liveValue, "", new ArrayList<>())
                            && EquivalenceStrategy.REAL_VALUE.equals(trial, liveValue)) {
                        candidates.add(liveValue);
                    }
                }
                String text = pathText(path);
                if (candidates.size() == 1) {
                    List<String> overruled = new ArrayList<>();
                    takeProtected(value, candidates.get(0), text, overruled);
                    taken.add(candidates.get(0));
                    overruled.stream().filter(p -> !skipped.contains(p)).forEach(skipped::add);
                    changed = true;
                } else if (candidates.size() > 1) {
                    notes.add(text + ": an entry matches " + candidates.size() + " entries here once their protected"
                            + " values are left aside, so it is left as a change");
                }
            }
        }
    }

    /**
     * Set the protected items of {@code desired} — directly in it, and through single-valued containers — to
     * those of {@code live}: taken where missing or different, removed where {@code live} has none. Returns
     * whether anything was set; the path of each protected item the desired value declared and the live one
     * overrules, under {@code prefix}, goes to {@code overruled}.
     */
    private static boolean takeProtected(PrismContainerValue<?> desired, PrismContainerValue<?> live, String prefix,
            List<String> overruled) {
        boolean set = false;
        for (Item<?, ?> item : new ArrayList<>(desired.getItems())) {
            Item<?, ?> liveItem = live.findItem(ItemPath.create(item.getElementName()));
            String here = (prefix.isEmpty() ? "" : prefix + "/") + item.getElementName().getLocalPart();
            if (DiffEngine.isProtectedItem(item) || liveItem != null && DiffEngine.isProtectedItem(liveItem)) {
                if (liveItem != null && item.equals(liveItem, EquivalenceStrategy.REAL_VALUE)) {
                    continue;
                }
                overruled.add(here);
                removeItem(desired, item);
                if (liveItem != null && !add(desired, liveItem)) {
                    return false;
                }
                set = true;
            } else if (isSingleValuedContainer(item) && liveItem instanceof PrismContainer<?> liveContainer
                    && !((PrismContainer<?>) item).getValues().isEmpty() && !liveContainer.getValues().isEmpty()) {
                set |= takeProtected(((PrismContainer<?>) item).getValues().get(0),
                        liveContainer.getValues().get(0), here, overruled);
            }
        }
        for (Item<?, ?> liveItem : live.getItems()) {
            if (desired.findItem(ItemPath.create(liveItem.getElementName())) != null) {
                continue;
            }
            // Missing from the file: a protected item, or a single-valued container that holds nothing else.
            if (DiffEngine.isProtectedItem(liveItem) || isSingleValuedContainer(liveItem)
                    && onlyProtected((PrismContainer<?>) liveItem)) {
                if (!add(desired, liveItem)) {
                    return false;
                }
                set = true;
            }
        }
        return set;
    }

    /** Whether {@code container} holds protected values, and nothing besides them. */
    private static boolean onlyProtected(PrismContainer<?> container) {
        boolean found = false;
        for (PrismContainerValue<?> value : container.getValues()) {
            for (Item<?, ?> item : value.getItems()) {
                if (DiffEngine.isProtectedItem(item)) {
                    found = true;
                } else if (isSingleValuedContainer(item) && onlyProtected((PrismContainer<?>) item)) {
                    found = true;
                } else {
                    return false;
                }
            }
        }
        return found;
    }

    /** Whether {@code value} holds a protected item, directly or through single-valued containers. */
    private static boolean holdsProtected(PrismContainerValue<?> value) {
        for (Item<?, ?> item : value.getItems()) {
            if (DiffEngine.isProtectedItem(item)) {
                return true;
            }
            if (item instanceof PrismContainer<?> container) {
                for (PrismContainerValue<?> child : container.getValues()) {
                    if (holdsProtected(child)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isSingleValuedContainer(Item<?, ?> item) {
        return item instanceof PrismContainer<?> && item.getDefinition() != null
                && item.getDefinition().isSingleValue();
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // the item carries its own value/definition types
    private static boolean add(PrismContainerValue<?> container, Item<?, ?> item) {
        try {
            ((PrismContainerValue) container).add(item.clone());
            return true;
        } catch (SchemaException e) {
            return false; // the entry then stays a change, which protectedValueLost judges
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // the item carries its own value/definition types
    private static void removeItem(PrismContainerValue<?> container, Item<?, ?> item) {
        ((PrismContainerValue) container).remove((Item) item);
    }

    private static PrismContainer<?> containerAt(PrismContainerValue<?> parent, QName name) {
        Item<?, ?> item = parent.findItem(ItemPath.create(name));
        return (item instanceof PrismContainer<?> container) ? container : null;
    }

    private static String pathText(ItemPath path) {
        List<String> names = new ArrayList<>();
        for (Object segment : path.getSegments()) {
            if (ItemPath.isName(segment)) {
                names.add(ItemPath.toName(segment).getLocalPart());
            }
        }
        return String.join("/", names);
    }
}
