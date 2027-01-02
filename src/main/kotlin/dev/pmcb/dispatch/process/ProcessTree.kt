package dev.pmcb.dispatch.process

private const val SCANS = 50
private const val PAUSE_MILLIS = 100L

internal fun endWithDescendants(
    isAlive: (ProcessHandle) -> Boolean = ProcessHandle::isAlive,
    roots: () -> List<ProcessHandle>,
): Boolean {
    val tree = mutableSetOf<ProcessHandle>()
    return listOf(ProcessHandle::destroy, ProcessHandle::destroyForcibly).any { end ->
        val ended = mutableSetOf<ProcessHandle>()
        generateSequence { treeOf(tree, roots()).filter(isAlive) }.take(SCANS).any { living ->
            living.filter(ended::add).forEach { end(it) }
            if (living.isNotEmpty()) Thread.sleep(PAUSE_MILLIS)
            living.isEmpty()
        }
    }
}

private fun treeOf(tree: MutableSet<ProcessHandle>, roots: List<ProcessHandle>): Set<ProcessHandle> {
    tree += roots
    tree += tree.filter { it.isAlive }.flatMap { it.descendants().toList() }
    return tree
}
