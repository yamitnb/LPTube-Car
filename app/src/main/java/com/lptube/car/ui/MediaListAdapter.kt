package com.lptube.car.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.lptube.car.R
import com.lptube.car.data.MediaTrack
import com.lptube.car.data.SourceType

class MediaListAdapter(
    private val onTrackClicked: (MediaTrack) -> Unit,
    private val onDownloadClicked: (MediaTrack) -> Unit
) : RecyclerView.Adapter<MediaListAdapter.TrackViewHolder>() {

    private val items = ArrayList<MediaTrack>()
    private var activeTrackId: String? = null
    private var accentColor: Int = 0xFFF43F5E.toInt()

    fun submitList(newItems: List<MediaTrack>) {
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = items.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                items[oldPos].id == newItems[newPos].id
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                items[oldPos] == newItems[newPos]
        })
        items.clear()
        items.addAll(newItems)
        diff.dispatchUpdatesTo(this)
    }

    fun setActiveTrack(trackId: String?) {
        if (activeTrackId == trackId) return
        val prevId = activeTrackId
        activeTrackId = trackId
        if (prevId != null) {
            val prevIdx = items.indexOfFirst { it.id == prevId }
            if (prevIdx >= 0) notifyItemChanged(prevIdx)
        }
        if (trackId != null) {
            val newIdx = items.indexOfFirst { it.id == trackId }
            if (newIdx >= 0) notifyItemChanged(newIdx)
        }
    }

    fun setAccentColor(color: Int) {
        accentColor = color
        notifyDataSetChanged()
    }

    fun currentItems(): List<MediaTrack> = items.toList()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrackViewHolder {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_media_track, parent, false)
        return TrackViewHolder(v)
    }

    override fun onBindViewHolder(holder: TrackViewHolder, position: Int) {
        val item = items[position]
        holder.bind(item, item.id == activeTrackId, accentColor, onTrackClicked, onDownloadClicked)
    }

    override fun getItemCount(): Int = items.size

    class TrackViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val root: View = itemView.findViewById(R.id.itemRoot)
        private val imgThumb: ImageView = itemView.findViewById(R.id.imgThumb)
        private val txtBadge: TextView = itemView.findViewById(R.id.txtItemBadge)
        private val txtTitle: TextView = itemView.findViewById(R.id.txtItemTitle)
        private val txtSubtitle: TextView = itemView.findViewById(R.id.txtItemSubtitle)
        private val txtDuration: TextView = itemView.findViewById(R.id.txtItemDuration)
        private val btnDownload: ImageButton = itemView.findViewById(R.id.btnItemDownload)

        fun bind(
            track: MediaTrack,
            isActive: Boolean,
            accentColor: Int,
            onClick: (MediaTrack) -> Unit,
            onDownload: (MediaTrack) -> Unit
        ) {
            root.setBackgroundResource(
                if (isActive) R.drawable.bg_track_item_active else R.drawable.bg_track_item
            )
            txtBadge.text = track.badgeLabel
            txtBadge.setTextColor(accentColor)
            txtTitle.text = track.title
            txtTitle.setTextColor(if (isActive) accentColor else 0xFF0F172A.toInt())
            txtSubtitle.text = track.subtitle
            txtDuration.text = track.durationText

            val canDownload = track.sourceType == SourceType.YOUTUBE_VIDEO && !track.isLive
            btnDownload.visibility = if (canDownload) View.VISIBLE else View.GONE
            btnDownload.setOnClickListener { onDownload(track) }

            ThumbnailLoader.loadInto(imgThumb, track)
            root.setOnClickListener { onClick(track) }
        }
    }
}
