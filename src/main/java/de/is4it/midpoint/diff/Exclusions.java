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

import com.evolveum.midpoint.prism.Item;
import com.evolveum.midpoint.prism.ItemDefinition;
import com.evolveum.midpoint.prism.Objectable;
import com.evolveum.midpoint.prism.PrismContainer;
import com.evolveum.midpoint.prism.PrismContainerValue;
import com.evolveum.midpoint.prism.PrismObject;
import com.evolveum.midpoint.prism.PrismValue;
import com.evolveum.midpoint.prism.equivalence.EquivalenceStrategy;
import com.evolveum.midpoint.prism.path.ItemName;

/**
 * What of a live object never goes into a tree file, and so is never part of what {@code pull} writes: the
 * items midgie does not deploy either.
 *
 * <ul>
 * <li><b>operational items</b> and <b>value metadata</b> — the server's own bookkeeping, rewritten on every
 * change, and meaningless on any other server;</li>
 * <li><b>protected values</b> — the ciphertext re-encrypts on every read, and deploy never writes it;</li>
 * <li><b>incomplete items</b> — the server did not send them, so there is nothing to write down;</li>
 * <li>items the policy marks <b>{@code apply=never}</b> — the server owns them outright;</li>
 * <li>the object's <b>version</b>, and <b>container ids</b> ({@link #dropIds}, once the ids have served to
 * pair the live entries with the tree's) — numbered by this server, and a file carrying them would pair entries
 * by number on another one.</li>
 * </ul>
 *
 * <p>Deploy leaves each of these alone for its own reasons (the diff skips protected and incomplete items,
 * {@code never} holds an item back, operational items are not compared), so a file written without them is
 * still complete for the deploy that reads it back: under {@code --scope full} nothing excluded here is
 * deleted.
 */
final class Exclusions {

    private Exclusions() {
    }

    /**
     * A live object with every excluded item taken out, and the paths that were worth naming.
     *
     * @param object the object as pull writes it: without the hollow values
     * @param full   the same, with each hollow value still in place, empty — what a file is compared against
     * @param hollow the container values of {@code full} that held something, but only what is taken out here
     */
    record Stripped(PrismObject<? extends Objectable> object, List<String> neverPaths, List<String> protectedPaths,
            List<String> incompletePaths, PrismObject<? extends Objectable> full, Set<PrismContainerValue<?>> hollow) {
    }

    /**
     * A copy of {@code live} without anything excluded. A container value emptied by that is pruned, so one that
     * held nothing but metadata does not survive as an empty element; one the server holds empty stays.
     */
    static Stripped strip(PrismObject<? extends Objectable> live, ApplyRules apply) {
        PrismObject<? extends Objectable> full = live.clone();
        full.setVersion(null);
        List<String> neverPaths = apply.stripNever(full);
        List<String> protectedPaths = new ArrayList<>();
        List<String> incompletePaths = new ArrayList<>();
        Set<PrismContainerValue<?>> hollow = Collections.newSetFromMap(new IdentityHashMap<>());
        clean(full.getValue(), "", protectedPaths, incompletePaths, hollow);
        full.getValue().deleteValueMetadata();
        PrismObject<? extends Objectable> object = full.clone();
        prune(full.getValue(), object.getValue(), hollow);
        return new Stripped(object, neverPaths, protectedPaths, incompletePaths, full,
                Collections.unmodifiableSet(hollow));
    }

    /**
     * A copy of {@code file}, a file's object, without each empty value of a single-valued container where the
     * server's value is hollow: it held only what is taken out here, so the two say the same — as deploy, which
     * does not compare what is taken out, judges them. Pull compares this copy with the server, so that it neither
     * deletes such an element from the file nor rewrites the list entry around it. An empty value the server
     * holds empty, or does not hold at all, stays: there the element does say something. List entries are never
     * left out, so the copy's list indices are the file's.
     */
    static PrismObject<? extends Objectable> withoutHollow(PrismObject<? extends Objectable> file, Stripped stripped) {
        PrismObject<? extends Objectable> copy = file.clone();
        if (!stripped.hollow().isEmpty()) {
            dropHollow(copy.getValue(), stripped.full().getValue(), stripped.hollow());
        }
        return copy;
    }

    private static void dropHollow(PrismContainerValue<?> file, PrismContainerValue<?> full,
            Set<PrismContainerValue<?>> hollow) {
        for (Item<?, ?> item : new ArrayList<>(file.getItems())) {
            ItemDefinition<?> definition = item.getDefinition();
            if (!(item instanceof PrismContainer<?> container) || definition == null || container.hasNoValues()) {
                continue;
            }
            Item<?, ?> counterpart = full.findItem(ItemName.fromQName(item.getElementName()));
            if (!(counterpart instanceof PrismContainer<?> fullContainer) || fullContainer.hasNoValues()) {
                continue;
            }
            if (definition.isSingleValue()) {
                PrismContainerValue<?> value = container.getValues().get(0);
                PrismContainerValue<?> fullValue = fullContainer.getValues().get(0);
                if (value.hasNoItems() && hollow.contains(fullValue)) {
                    removeItem(file, item);
                } else {
                    dropHollow(value, fullValue, hollow);
                }
                continue;
            }
            for (PrismContainerValue<?> entry : container.getValues()) {
                PrismContainerValue<?> pair = pairOf(entry, fullContainer, hollow);
                if (pair != null) {
                    dropHollow(entry, pair, hollow);
                }
            }
        }
    }

    /**
     * The entry of {@code full} that {@code entry}, a file's list entry, stands for: the one its natural key names,
     * else the one it equals once the hollow values are left out on both sides, else the one its container id
     * names. The id comes last, as the file's ids may have been numbered on another server.
     */
    private static PrismContainerValue<?> pairOf(PrismContainerValue<?> entry, PrismContainer<?> full,
            Set<PrismContainerValue<?>> hollow) {
        PrismContainerValue<?> byKey = NaturalKeys.match(full, entry, null);
        if (byKey != null) {
            return byKey;
        }
        for (PrismContainerValue<?> candidate : full.getValues()) {
            PrismContainerValue<?> mine = entry.clone();
            dropHollow(mine, candidate, hollow);
            PrismContainerValue<?> theirs = candidate.clone();
            prune(candidate, theirs, hollow);
            if (mine.equals(theirs, EquivalenceStrategy.REAL_VALUE)) {
                return candidate;
            }
        }
        return NaturalKeys.match(full, entry, entry.getId());
    }

    /**
     * Take out of {@code copy}, a clone of {@code original}, the values that are hollow in {@code original}, and
     * the items that leaves without a value. A clone keeps the order of items and values, so the two are walked
     * side by side.
     */
    private static void prune(PrismContainerValue<?> original, PrismContainerValue<?> copy,
            Set<PrismContainerValue<?>> hollow) {
        for (Item<?, ?> item : original.getItems()) {
            if (!(item instanceof PrismContainer<?> nested)) {
                continue;
            }
            Item<?, ?> copied = copy.findItem(ItemName.fromQName(item.getElementName()));
            List<PrismValue> gone = new ArrayList<>();
            for (int i = 0; i < nested.getValues().size(); i++) {
                PrismContainerValue<?> value = nested.getValues().get(i);
                PrismContainerValue<?> copiedValue = (PrismContainerValue<?>) copied.getValues().get(i);
                if (hollow.contains(value)) {
                    gone.add(copiedValue);
                } else {
                    prune(value, copiedValue, hollow);
                }
            }
            for (PrismValue value : gone) {
                removeValue(copied, value);
            }
            if (copied.hasNoValues()) {
                removeItem(copy, copied);
            }
        }
    }

    /** Take every container id out of {@code object}. */
    static void dropIds(PrismObject<? extends Objectable> object) {
        dropIds(object.getValue());
    }

    private static void dropIds(PrismContainerValue<?> container) {
        for (Item<?, ?> item : container.getItems()) {
            if (item instanceof PrismContainer<?> nested) {
                for (PrismContainerValue<?> value : nested.getValues()) {
                    value.setId(null);
                    dropIds(value);
                }
            }
        }
    }

    /**
     * Take the excluded items out of {@code container}, and collect in {@code hollow} each container value below
     * it that held something but is left with nothing, or only with hollow values. A value the server holds
     * empty is content — a task's {@code <work><cleanup/></work>} says which work it does — and is never hollow.
     */
    private static void clean(PrismContainerValue<?> container, String prefix, List<String> protectedPaths,
            List<String> incompletePaths, Set<PrismContainerValue<?>> hollow) {
        List<Item<?, ?>> drop = new ArrayList<>();
        for (Item<?, ?> item : container.getItems()) {
            String path = prefix.isEmpty()
                    ? item.getElementName().getLocalPart()
                    : prefix + "/" + item.getElementName().getLocalPart();
            ItemDefinition<?> definition = item.getDefinition();
            if (definition != null && definition.isOperational()) {
                drop.add(item);
                continue;
            }
            if (item.isIncomplete()) {
                incompletePaths.add(path);
                drop.add(item);
                continue;
            }
            if (DiffEngine.isProtectedItem(item)) {
                protectedPaths.add(path);
                drop.add(item);
                continue;
            }
            for (PrismValue value : item.getValues()) {
                value.deleteValueMetadata();
            }
            if (item instanceof PrismContainer<?> nested) {
                for (PrismContainerValue<?> value : nested.getValues()) {
                    if (value.hasNoItems()) {
                        continue;
                    }
                    clean(value, path, protectedPaths, incompletePaths, hollow);
                    if (holdsOnlyHollow(value, hollow)) {
                        hollow.add(value);
                    }
                }
            }
        }
        for (Item<?, ?> item : drop) {
            removeItem(container, item);
        }
    }

    /** Whether nothing is left in {@code value} but hollow values. */
    private static boolean holdsOnlyHollow(PrismContainerValue<?> value, Set<PrismContainerValue<?>> hollow) {
        for (Item<?, ?> item : value.getItems()) {
            if (!(item instanceof PrismContainer<?> nested)) {
                return false;
            }
            for (PrismContainerValue<?> nestedValue : nested.getValues()) {
                if (!hollow.contains(nestedValue)) {
                    return false;
                }
            }
        }
        return true;
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // the value's type is the item's by construction
    private static void removeValue(Item<?, ?> item, PrismValue value) {
        ((Item) item).remove(value);
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // the item carries its own value/definition types
    private static void removeItem(PrismContainerValue<?> container, Item<?, ?> item) {
        ((PrismContainerValue) container).remove((Item) item);
    }
}
