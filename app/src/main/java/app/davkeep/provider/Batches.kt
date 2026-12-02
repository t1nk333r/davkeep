package app.davkeep.provider

/**
 * [items] in order, cut into runs whose estimated [cost] stays within [maxBytes] and whose length
 * stays within [maxItems].
 *
 * A run is closed before the item that would pass either bound, so an item larger than [maxBytes]
 * on its own is a run of one rather than a reason to stop: whether it fits is the transaction's to
 * say, and a run of one is what can be retried without its neighbours.
 */
internal fun <T> budgetGroups(items: List<T>, maxBytes: Long, maxItems: Int, cost: (T) -> Long): List<List<T>> {
    val runs = ArrayList<List<T>>()
    var run = ArrayList<T>()
    var queued = 0L
    for (item in items) {
        val itemCost = cost(item)
        if (run.isNotEmpty() && (queued + itemCost > maxBytes || run.size >= maxItems)) {
            runs += run
            run = ArrayList()
            queued = 0L
        }
        run += item
        queued += itemCost
    }
    if (run.isNotEmpty()) runs += run
    return runs
}

/**
 * Writes [items] through [write], halving the group for as long as it does not fit in one
 * transaction.
 *
 * [write] returns null when the group did not fit, and is told whether the group is a part of a
 * larger one that did not: a `TransactionTooLargeException` can come from the reply after the
 * provider committed the batch, so a part must be built from the rows as they are now and not from
 * the reading the whole group was built from. An item that does not fit even alone goes to [alone],
 * and [plus] adds up what the parts did. [items] is never empty: a group holds at least one item.
 */
internal fun <I, T> writeHalving(
    items: List<I>,
    write: (part: List<I>, split: Boolean) -> T?,
    alone: (I) -> T,
    plus: (T, T) -> T,
    split: Boolean = false,
): T {
    require(items.isNotEmpty()) { "a group holds at least one item" }
    write(items, split)?.let { return it }
    if (items.size == 1) return alone(items.single())
    val half = items.size / 2
    return plus(
        writeHalving(items.subList(0, half), write, alone, plus, split = true),
        writeHalving(items.subList(half, items.size), write, alone, plus, split = true),
    )
}
