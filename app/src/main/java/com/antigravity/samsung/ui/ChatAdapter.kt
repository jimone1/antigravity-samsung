package com.antigravity.samsung.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.antigravity.samsung.R
import com.antigravity.samsung.databinding.ItemChatAssistantBinding
import com.antigravity.samsung.databinding.ItemChatNoticeBinding
import com.antigravity.samsung.databinding.ItemChatToolBinding
import com.antigravity.samsung.databinding.ItemChatUserBinding
import com.antigravity.samsung.runtime.ChatItem
import java.util.Locale

class ChatAdapter : ListAdapter<ChatItem, RecyclerView.ViewHolder>(DiffCallback) {

    private val expandedIds = mutableSetOf<String>()

    override fun submitList(list: List<ChatItem>?, commitCallback: Runnable?) {
        if (list.isNullOrEmpty()) {
            expandedIds.clear()
        }
        super.submitList(list, commitCallback)
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is ChatItem.UserMessage -> TYPE_USER
        is ChatItem.AssistantMessage -> TYPE_ASSISTANT
        is ChatItem.ToolCard -> TYPE_TOOL
        is ChatItem.SystemNotice -> TYPE_NOTICE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_USER -> UserVH(ItemChatUserBinding.inflate(inflater, parent, false))
            TYPE_ASSISTANT -> AssistantVH(ItemChatAssistantBinding.inflate(inflater, parent, false))
            TYPE_TOOL -> ToolVH(ItemChatToolBinding.inflate(inflater, parent, false))
            else -> NoticeVH(ItemChatNoticeBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is ChatItem.UserMessage -> (holder as UserVH).bind(item)
            is ChatItem.AssistantMessage -> (holder as AssistantVH).bind(item)
            is ChatItem.ToolCard -> (holder as ToolVH).bind(item)
            is ChatItem.SystemNotice -> (holder as NoticeVH).bind(item)
        }
    }

    class UserVH(private val b: ItemChatUserBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: ChatItem.UserMessage) {
            b.tvUserMessage.text = item.text
        }
    }

    class AssistantVH(private val b: ItemChatAssistantBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: ChatItem.AssistantMessage) {
            val ctx = b.root.context
            b.tvAssistantLabel.text = when {
                item.isError -> "Antigravity · 错误"
                item.isStreaming -> "Antigravity · 正在生成…"
                else -> "Antigravity"
            }
            b.tvAssistantLabel.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    when {
                        item.isError -> R.color.accent_red
                        item.isStreaming -> R.color.accent_mint
                        else -> R.color.accent_blue
                    }
                )
            )
            b.tvAssistantBody.text = item.text.ifEmpty { "正在连接三星手机上的 Antigravity 运行时…" }
            if (item.metaFooter.isNullOrBlank()) {
                b.tvAssistantFooter.visibility = View.GONE
            } else {
                b.tvAssistantFooter.visibility = View.VISIBLE
                b.tvAssistantFooter.text = item.metaFooter
            }
        }
    }

    inner class ToolVH(private val b: ItemChatToolBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: ChatItem.ToolCard) {
            val ctx = b.root.context
            val isRunning = item.state.equals("ACTIVE", ignoreCase = true)
            val hasErr = !item.errorMessage.isNullOrBlank() ||
                item.state.equals("ERROR", ignoreCase = true)
            val isExpanded = item.id in expandedIds

            b.tvToolStatusDot.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    when {
                        hasErr -> R.color.accent_red
                        isRunning -> R.color.accent_amber
                        else -> R.color.accent_mint
                    }
                )
            )

            val durSuffix = item.durationSeconds?.let {
                String.format(Locale.US, " (%.2fs)", it)
            }.orEmpty()
            val stateTag = when {
                hasErr -> "失败"
                isRunning -> "执行中…"
                else -> "完成"
            }
            b.tvToolTitle.text = "${item.toolName} · $stateTag$durSuffix"

            val preview = when {
                hasErr -> item.errorMessage?.takeIf { it.isNotBlank() }
                    ?: item.output.replace("\n", " ").take(140).ifBlank { "工具执行失败" }
                item.parametersJson.isNotBlank() -> item.parametersJson.replace("\n", " ").take(140)
                item.output.isNotBlank() -> item.output.replace("\n", " ").take(140)
                else -> "等待工具输出…"
            }
            b.tvToolPreview.text = preview
            b.tvToolToggle.text = if (isExpanded) "收起" else "展开"

            if (isExpanded) {
                val sb = StringBuilder()
                if (item.parametersJson.isNotBlank()) {
                    sb.appendLine("参数:")
                    sb.appendLine(item.parametersJson)
                }
                if (item.output.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.appendLine()
                    sb.appendLine("输出:")
                    sb.appendLine(item.output.take(4000))
                }
                if (!item.errorMessage.isNullOrBlank()) {
                    if (sb.isNotEmpty()) sb.appendLine()
                    sb.appendLine("错误:")
                    sb.appendLine(item.errorMessage)
                }
                b.tvToolDetails.text = sb.toString().trim().ifBlank { "(无详细信息)" }
                b.tvToolDetails.visibility = View.VISIBLE
            } else {
                b.tvToolDetails.visibility = View.GONE
            }

            b.toolHeaderRow.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                if (!expandedIds.add(item.id)) {
                    expandedIds.remove(item.id)
                }
                notifyItemChanged(pos)
            }
        }
    }

    class NoticeVH(private val b: ItemChatNoticeBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: ChatItem.SystemNotice) {
            b.tvNotice.text = item.text
        }
    }

    companion object {
        private const val TYPE_USER = 1
        private const val TYPE_ASSISTANT = 2
        private const val TYPE_TOOL = 3
        private const val TYPE_NOTICE = 4

        private val DiffCallback = object : DiffUtil.ItemCallback<ChatItem>() {
            override fun areItemsTheSame(oldItem: ChatItem, newItem: ChatItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: ChatItem, newItem: ChatItem): Boolean =
                oldItem == newItem
        }
    }
}
