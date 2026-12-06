package com.ldp.reader.ui.adapter.view

import android.widget.ImageView
import android.widget.TextView
import com.ldp.reader.R
import com.ldp.reader.databinding.ItemSearchBookBinding
import com.ldp.reader.model.bean.BookSearchResult
import com.ldp.reader.ui.base.adapter.ViewHolderImpl
import com.ldp.reader.ui.image.BookCoverLoader

/**
 * Created by ldp on 17-6-2.
 */
class SearchBookHolder(
    private val isPreparing: (BookSearchResult) -> Boolean = { false }
) : ViewHolderImpl<BookSearchResult>() {
    private lateinit var mIvCover: ImageView
    private lateinit var mTvName: TextView
    private lateinit var mTvBrief: TextView

    override fun initView() {
        val binding = ItemSearchBookBinding.bind(getItemView())
        mIvCover = binding.searchBookIvCover
        mTvName = binding.searchBookTvName
        mTvBrief = binding.searchBookTvBrief
    }

    override fun onBind(book: BookSearchResult, pos: Int) {
        BookCoverLoader.load(
            listOfNotNull(book.cover) + book.coverCandidates.orEmpty(),
            mIvCover,
            R.drawable.ic_book_cover_placeholder
        )
        mTvName.text = book.title
        val details = listOf(book.author, book.desc)
            .map { it?.trim().orEmpty() }
            .filter { it.isNotBlank() }
        val status = when {
            book.readingReady -> null
            isPreparing(book) -> "正在准备阅读…"
            else -> "这本书还在加载"
        }
        mTvBrief.text = (listOfNotNull(status) + details).joinToString(" | ")
    }

    override fun getItemLayoutId(): Int {
        return R.layout.item_search_book
    }
}
