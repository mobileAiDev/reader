package com.ldp.reader.ui.adapter

import androidx.recyclerview.widget.DiffUtil
import com.ldp.reader.model.bean.BookSearchResult
import com.ldp.reader.ui.activity.SearchViewModel
import com.ldp.reader.ui.adapter.view.SearchBookHolder
import com.ldp.reader.ui.base.adapter.BaseListAdapter
import com.ldp.reader.ui.base.adapter.IViewHolder

class SearchBookAdapter : BaseListAdapter<BookSearchResult>() {
    private var preparingKeys: Set<String> = emptySet()

    override fun createViewHolder(viewType: Int): IViewHolder<BookSearchResult> {
        return SearchBookHolder { book -> SearchViewModel.searchResultKey(book) in preparingKeys }
    }

    /**
     * Incremental update for progressive search results: unchanged rows are not rebound (no cover
     * reload / flicker), and identity is the normalized title+author so a row that only changed its
     * route, cover or readiness is updated in place.
     */
    fun submitBooks(books: List<BookSearchResult>, preparing: Set<String> = preparingKeys) {
        val old = mList.toList()
        val oldPreparing = preparingKeys
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = books.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                return SearchViewModel.searchResultKey(old[oldItemPosition]) ==
                    SearchViewModel.searchResultKey(books[newItemPosition])
            }

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val before = old[oldItemPosition]
                val after = books[newItemPosition]
                val key = SearchViewModel.searchResultKey(after)
                return before.routeId == after.routeId &&
                    before.title == after.title &&
                    before.author == after.author &&
                    before.cover == after.cover &&
                    before.coverCandidates.orEmpty() == after.coverCandidates.orEmpty() &&
                    before.desc == after.desc &&
                    before.readingReady == after.readingReady &&
                    before.sourceCount == after.sourceCount &&
                    (key in oldPreparing) == (key in preparing)
            }
        })
        mList.clear()
        mList.addAll(books)
        preparingKeys = preparing
        diff.dispatchUpdatesTo(this)
    }

    fun updatePreparing(preparing: Set<String>) {
        if (preparing == preparingKeys) return
        submitBooks(mList.toList(), preparing)
    }

    override fun refreshItems(list: List<BookSearchResult>) {
        if (list.isEmpty()) {
            preparingKeys = emptySet()
        }
        super.refreshItems(list)
    }

    override fun clear() {
        preparingKeys = emptySet()
        super.clear()
    }
}
