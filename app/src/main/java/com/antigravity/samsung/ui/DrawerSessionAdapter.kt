package com.antigravity.samsung.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.antigravity.samsung.R
import com.antigravity.samsung.databinding.ItemDrawerSessionBinding
import com.antigravity.samsung.runtime.AgyRuntimeManager
import com.antigravity.samsung.runtime.ModelListParser
import com.antigravity.samsung.runtime.SessionRecord
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class DrawerSessionAdapter(
    private val onOpen: (SessionRecord) -> Unit,
    private val onDelete: (SessionRecord) -> Unit
) : ListAdapter<SessionRecord, DrawerSessionAdapter.VH>(DiffCallback) {

    var activeSessionId: String? = null
        set(value) {
            val prev = field
            if (prev == value) return
            field = value
            currentList.forEachIndexed { index, record ->
                if (record.id == prev || record.id == value) {
                    notifyItemChanged(index)
                }
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val inflater = LayoutInflater.from(parent.context)
        return VH(ItemDrawerSessionBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    inner class VH(private val b: ItemDrawerSessionBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(record: SessionRecord) {
            val ctx = b.root.context
            val isActive = record.id == activeSessionId

            if (isActive) {
                val density = ctx.resources.displayMetrics.density
                b.sessionRowRoot.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * density
                    setColor(ContextCompat.getColor(ctx, R.color.bg_surface_elevated))
                    setStroke(
                        (1.5f * density).toInt().coerceAtLeast(1),
                        ContextCompat.getColor(ctx, R.color.accent_blue)
                    )
                }
            } else {
                b.sessionRowRoot.setBackgroundResource(R.drawable.bg_tool_card)
            }

            b.tvSessionTitle.text = record.title.ifBlank { record.id.take(12) }

            if (record.model.isNotBlank()) {
                b.tvSessionModelBadge.visibility = View.VISIBLE
                b.tvSessionModelBadge.text = ModelListParser.displayLabelForModel(
                    record.model,
                    AgyRuntimeManager.availableModels.value
                )
            } else {
                b.tvSessionModelBadge.visibility = View.GONE
            }

            b.tvSessionProject.text = record.project.ifBlank { "默认项目" }
            b.tvSessionTime.text = formatRelativeTime(record.updatedAtMs)

            b.sessionRowRoot.setOnClickListener { onOpen(record) }
            b.btnDeleteSession.setOnClickListener { onDelete(record) }
        }
    }

    companion object {
        private val DATE_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.US)

        private fun formatRelativeTime(updatedAtMs: Long): String {
            if (updatedAtMs <= 0L) return ""
            val diffMs = (System.currentTimeMillis() - updatedAtMs).coerceAtLeast(0L)
            return when {
                diffMs < 60_000L -> "刚刚"
                diffMs < 3_600_000L -> "${diffMs / 60_000L}m前"
                diffMs < 86_400_000L -> "${diffMs / 3_600_000L}h前"
                else -> runCatching {
                    Instant.ofEpochMilli(updatedAtMs)
                        .atZone(ZoneId.systemDefault())
                        .format(DATE_FMT)
                }.getOrDefault("")
            }
        }

        private val DiffCallback = object : DiffUtil.ItemCallback<SessionRecord>() {
            override fun areItemsTheSame(oldItem: SessionRecord, newItem: SessionRecord): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: SessionRecord, newItem: SessionRecord): Boolean =
                oldItem == newItem
        }
    }
}
