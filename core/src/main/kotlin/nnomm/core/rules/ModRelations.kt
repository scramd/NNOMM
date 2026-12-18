package nnomm.core.rules

import nnomm.core.model.AppState

enum class Relation(val heading: String) {
    Needs("Needs"),
    NeededBy("Needed by"),
    Conflicts("Conflicts with"),
}

fun AppState.directDependencies(id: String): List<String> =
    artifact(id)
        ?.let { it.dependencies + listOfNotNull(it.extends) }
        .orEmpty()
        .map { it.id }
        .distinct()
        .filter { it != id }

/** Follow direct links, then dependency links only, excluding the previous root. */
fun AppState.modRelations(id: String, parent: String? = null): Map<Relation, List<String>> {
    val users = catalog.map { it.id }.filter { it in installed && id in directDependencies(it) }
    val conflicts =
        if (parent == null) {
            val declared = artifact(id)?.incompatibilities.orEmpty().map { it.id }.toSet()
            val known =
                catalog.map { it.id }.filter { other ->
                    other in declared ||
                        artifact(other)?.incompatibilities.orEmpty().any { it.id == id }
                }
            known + declared
        } else emptyList()
    return mapOf(
            Relation.Needs to directDependencies(id),
            Relation.NeededBy to users,
            Relation.Conflicts to conflicts,
        )
        .mapValues { (_, links) -> links.distinct().filter { it != id && it != parent } }
        .filterValues { it.isNotEmpty() }
}
