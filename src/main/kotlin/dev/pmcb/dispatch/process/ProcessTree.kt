package dev.pmcb.dispatch.process

private const val SCANS = 50
private const val PAUSE_MILLIS = 100L

internal fun endWithDescendants(roots: () -> List<ProcessHandle>) {
    val tree = mutableSetOf<ProcessHandle>()
    listOf(ProcessHandle::destroy, ProcessHandle::destroyForcibly).any { end ->
        val ended = mutableSetOf<ProcessHandle>()
        generateSequence { livingOf(tree, roots()) }.take(SCANS).any { living ->
            living.filter(ended::add).forEach { end(it) }
            if (living.isNotEmpty()) Thread.sleep(PAUSE_MILLIS)
            living.isEmpty()
        }
    }
}

private fun livingOf(tree: MutableSet<ProcessHandle>, roots: List<ProcessHandle>): List<ProcessHandle> {
    tree += roots
    tree += tree.flatMap { it.descendants().toList() }
    return tree.filter { it.isAlive }
}
