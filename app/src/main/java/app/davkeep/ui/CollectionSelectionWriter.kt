package app.davkeep.ui

import android.accounts.Account
import app.davkeep.core.AccountStore
import app.davkeep.core.CollectionUpdate
import app.davkeep.core.DavCollection

/**
 * [AccountStore.updateCollections] for the common case of one field on one Collection.
 *
 * The store's own entry point does the work that matters: it reads the record as it is now, under
 * the store's record lock, so two quick toggles cannot have the second undo the first, and a walk's
 * merge landing seconds later cannot undo either. This only names the one Collection to change.
 *
 * @return the lists before and after the write, or null when the Account has no record or is
 * disconnected.
 * @throws IllegalStateException when the Account has no such Collection — a Collection removed while
 * its screen was open is not silently recreated by the write.
 */
internal fun AccountStore.updateCollection(
    account: Account,
    collectionId: String,
    change: (DavCollection) -> DavCollection,
): CollectionUpdate? = updateCollections(account) { current ->
    check(current.any { it.id == collectionId }) { "no such Collection on this Account" }
    current.map { if (it.id == collectionId) change(it) else it }
}

/**
 * Adds a Collection the user named by URL, or refreshes it when it is already stored.
 *
 * Re-adding a stored URL refreshes what the server says about it and keeps what the user decided:
 * it does not deselect it, and it does not stop sending its edits.
 */
internal fun AccountStore.putCollection(account: Account, collection: DavCollection): CollectionUpdate? =
    updateCollections(account) { current ->
        val prior = current.firstOrNull { it.id == collection.id }
        val placed = if (prior == null) {
            collection
        } else {
            collection.copy(selected = prior.selected, writable = prior.writable)
        }
        current.filterNot { it.id == collection.id } + placed
    }
