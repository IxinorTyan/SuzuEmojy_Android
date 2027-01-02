package com.suzu.test.resource.sync

/** Pure three-way merge. The caller chooses priority; neither transport nor device type decides it. */
internal class SyncMerge private constructor(
    val preferred: SyncPlan, val other: SyncPlan, val conflicts: List<Conflict>
) {
    enum class Kind { RESOURCE_DELETE_EDIT, CATEGORY_DELETE_EDIT, NAME, ICON, NAME_COLLISION, CATEGORY_ORDER, RESOURCE_ORDER }
    data class Conflict(val kind: Kind, val id: String? = null)

    companion object {
        fun reconcile(
            baseline: SyncLibrary?, preferred: SyncLibrary, other: SyncLibrary, revision: String,
            held: Set<String> = emptySet(), previouslyHeld: Set<String> = emptySet(), incomplete: Boolean = false
        ): SyncMerge {
            val left = preferred.validate().without(held)
            val right = other.validate().without(held)
            // A checkpoint may include recovery rows beyond the live library limit.
            val old = baseline?.without(held)?.validateHistory(previouslyHeld) ?: SyncLibrary(emptyList(), emptyList())
            val merge = Merge(old, left, right, held.isNotEmpty() || incomplete)
            val target = merge.target(previouslyHeld).validate()
            val ids = target.categories.mapTo(hashSetOf()) { it.id }
            val toLeft = SyncAssets.needed(left, target)
            val toRight = SyncAssets.needed(right, target)
            return SyncMerge(
                SyncPlan.create(preferred, held, revision, target,
                    left.categories.filter { it.id in ids }.associate { it.id to it.id }, held, toRight),
                SyncPlan.create(other, held, revision, target,
                    merge.aliases.entries.filter { it.value in ids }.associate { it.value to it.key }, held, toLeft),
                merge.conflicts
            )
        }
    }
}

internal fun SyncLibrary.without(held: Set<String>) =
    if (held.isEmpty()) this else copy(resources = resources.filterNot { it.key in held })

private class Merge(val old: SyncLibrary, val left: SyncLibrary, other: SyncLibrary, incomplete: Boolean) {
    val conflicts = mutableListOf<SyncMerge.Conflict>()
    private val leftGroups = left.categories.associateBy { it.id }
    // Defer one-sided folder deletions, but keep the original links for image edit detection.
    private val oldGroups = old.categories.associateByTo(linkedMapOf()) { it.id }.apply {
        if (incomplete) {
            val ids = other.categories.mapTo(hashSetOf()) { it.id }
            keys.removeAll { (it in leftGroups) != (it in ids) }
        }
    }
    // Only newly created folders can be joined by name. Existing IDs outrank names.
    val aliases: Map<String, String> = run {
        val names = left.categories.filterNot { it.id in oldGroups }.associate { it.name to it.id }
        val taken = other.categories.mapTo(hashSetOf()) { it.id }
        other.categories.associate { group ->
            val match = names[group.name]
            group.id to if (group.id !in oldGroups && group.id !in leftGroups &&
                match != null && match !in taken) match else group.id
        }
    }
    private val right = if (aliases.all { it.key == it.value }) other else SyncLibrary(
        other.categories.map { it.copy(id = aliases.getValue(it.id)) },
        other.resources.map { it.copy(categories = it.categories.map(aliases::getValue)) }
    )
    private val rightGroups = right.categories.associateBy { it.id }
    private val oldImages = old.resources.associateBy { it.key }
    private val leftImages = left.resources.associateBy { it.key }
    private val rightImages = right.resources.associateBy { it.key }
    private val restoreMembers = hashSetOf<String>()

    fun target(previouslyHeld: Set<String>): SyncLibrary {
        val groups = mergeGroups()
        val images = mergeImages(groups.keys)
        return SyncLibrary(
            order(oldGroups.keys, leftGroups.keys, rightGroups.keys, groups.keys, SyncMerge.Kind.CATEGORY_ORDER)
                .map(groups::getValue),
            order(oldImages.keys - previouslyHeld, leftImages.keys, rightImages.keys, images.keys, SyncMerge.Kind.RESOURCE_ORDER)
                .map(images::getValue)
        )
    }

    private fun mergeGroups(): MutableMap<String, SyncCategory> {
        val result = linkedMapOf<String, SyncCategory>()
        val priorMembers by lazy { old.members() }
        val leftMembers by lazy { left.members() }
        val rightMembers by lazy { right.members() }
        for (id in leftGroups.keys + rightGroups.keys) {
            val prior = oldGroups[id]
            val a = leftGroups[id]
            val b = rightGroups[id]
            if (a != null && b != null) {
                result[id] = SyncCategory(id,
                    field(prior?.name, a.name, b.name, id, SyncMerge.Kind.NAME),
                    field(prior?.icon, a.icon, b.icon, id, SyncMerge.Kind.ICON))
                continue
            }
            val kept = a ?: checkNotNull(b)
            if (prior == null) {
                result[id] = kept
                continue
            }
            val members = if (a != null) leftMembers else rightMembers
            val live = if (a != null) leftImages else rightImages
            if (kept != prior || members[id].orEmpty() != priorMembers[id].orEmpty().filterTo(hashSetOf(), live::containsKey)) {
                conflicts.add(SyncMerge.Conflict(SyncMerge.Kind.CATEGORY_DELETE_EDIT, id))
                if (a != null) {
                    result[id] = a
                    restoreMembers.add(id)
                }
            }
        }
        resolveNames(result)
        return result
    }

    private fun SyncLibrary.members(): Map<String, Set<String>> {
        val result = mutableMapOf<String, MutableSet<String>>()
        for (image in resources) for (id in image.categories)
            result.getOrPut(id) { hashSetOf() }.add(image.key)
        return result
    }

    private fun <T> field(prior: T?, a: T, b: T, id: String, kind: SyncMerge.Kind): T {
        if (a == prior) return b
        if (b != prior && a != b) conflicts.add(SyncMerge.Conflict(kind, id))
        return a
    }

    private fun resolveNames(groups: MutableMap<String, SyncCategory>) {
        val byName = groups.values.groupBy { it.name }
        val used = byName.keys.toMutableSet()
        val rename = mutableListOf<SyncCategory>()
        for ((name, matches) in byName) {
            if (matches.size == 1) continue
            val ranked = matches.sortedWith(compareBy<SyncCategory> { leftGroups[it.id]?.name != name }
                .thenBy { it.id !in leftGroups }.thenBy { it.id })
            for (group in ranked.drop(1)) {
                conflicts.add(SyncMerge.Conflict(SyncMerge.Kind.NAME_COLLISION, group.id))
                val original = leftGroups[group.id]?.name
                if (original != null && used.add(original)) groups[group.id] = group.copy(name = original)
                else rename.add(group)
            }
        }
        for (group in rename) {
            var number = 2
            var candidate: String
            do {
                val suffix = " (${number++})"
                val prefix = group.name.take(256 - suffix.length).dropLastWhile(Char::isHighSurrogate)
                candidate = prefix.trimEnd() + suffix
            } while (!used.add(candidate))
            groups[group.id] = group.copy(name = candidate)
        }
    }

    private fun mergeImages(groups: Set<String>): Map<String, SyncResource> {
        val result = linkedMapOf<String, SyncResource>()
        for (key in leftImages.keys + rightImages.keys) {
            val prior = oldImages[key]
            val a = leftImages[key]
            val b = rightImages[key]
            if (a == null || b == null) {
                val kept = a ?: checkNotNull(b)
                if (prior != null) {
                    val original = if (a != null) prior.categories.filterTo(hashSetOf(), leftGroups::containsKey)
                        else prior.categories.mapNotNullTo(hashSetOf(), aliases::get)
                    // Deleting a folder alone is not an edit to each of its images.
                    if (kept.keywords.toSet() == prior.keywords.toSet() &&
                        kept.categories.toSet() == original) continue
                    conflicts.add(SyncMerge.Conflict(SyncMerge.Kind.RESOURCE_DELETE_EDIT, key))
                    if (a == null) continue
                }
                result[key] = kept.copy(categories = kept.categories.filter(groups::contains))
                continue
            }
            val links = combine(prior?.categories?.filter(oldGroups::containsKey), a.categories, b.categories)
            val restored = if (restoreMembers.isEmpty()) links else
                (links + a.categories.filter(restoreMembers::contains)).distinct().sorted()
            result[key] = SyncResource(key, combine(prior?.keywords, a.keywords, b.keywords),
                restored.filter(groups::contains))
        }
        return result
    }

    private fun combine(prior: List<String>?, a: List<String>, b: List<String>): List<String> {
        if (a == b) return a.sorted()
        val known = prior.orEmpty().toSet()
        val first = a.toSet()
        val second = b.toSet()
        return (first + second).filter { it !in known || (it in first && it in second) }.sorted()
    }

    private fun order(
        prior: Set<String>, a: Set<String>, b: Set<String>, keep: Set<String>, kind: SyncMerge.Kind
    ): List<String> {
        val common = prior.filter { it in a && it in b && it in keep }
        val known = common.toHashSet()
        val first = a.filter(known::contains)
        val second = b.filter(known::contains)
        if (first != common && second != common && first != second) conflicts.add(SyncMerge.Conflict(kind))
        val takeSecond = first == common && second != common
        val primary = if (takeSecond) b else a
        val secondary = if (takeSecond) a else b
        return anchored(primary, secondary, keep)
    }
}

/** A partial target omits held images; their previous metadata still proves they existed. */
internal fun SyncPlan.nextBaseline(previous: SyncLibrary?): SyncLibrary {
    if (previous == null || held.isEmpty()) return target
    val images = target.resources.associateBy { it.key }
    val groups = target.categories.mapTo(hashSetOf()) { it.id }
    val retained = previous.resources.filter { it.key in held }.associateBy { it.key }
    val order = anchored(images.keys, previous.resources.map { it.key }, images.keys + retained.keys)
    return target.copy(resources = order.map { key ->
        images[key] ?: retained.getValue(key).let { it.copy(categories = it.categories.filter(groups::contains)) }
    })
}

// Insert each run of new items immediately before its next surviving neighbor.
private fun anchored(primary: Set<String>, secondary: Collection<String>, keep: Set<String>): List<String> {
    val before = mutableMapOf<String, List<String>>()
    var run = mutableListOf<String>()
    for (id in secondary) {
        if (id !in keep) continue
        if (id !in primary) run.add(id)
        else if (run.isNotEmpty()) {
            before[id] = run
            run = mutableListOf()
        }
    }
    return buildList {
        for (id in primary) if (id in keep) {
            addAll(before[id].orEmpty())
            add(id)
        }
        addAll(run)
    }
}
