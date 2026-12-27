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
    private val onDownloadClicked: (MediaTrack) -> Unit,
    private val onDeleteClicked: (MediaTrack) -> Unit = {}
) : RecyclerView.Adapter<MediaListAdapter.TrackViewHolder>() {

    private val items = ArrayList<MediaTrack>()
    private var activeTrackId: String? = null
    private var isActivePlaying: Boolean = false
    private var accentColor: Int = 0xFF3B82F6.toInt()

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

    fun setActiveTrack(trackId: String?, isPlaying: Boolean = false) {
        if (activeTrackId == trackId && isActivePlaying == isPlaying) return
        val prevId = activeTrackId
        activeTrackId = trackId
        isActivePlaying = isPlaying
        if (prevId != null) {
            val prevIdx = items.indexOfFirst { it.id == prevId }
            if (prevIdx >= 0) notifyItemChanged(prevIdx)
        }
        if (trackId != null && trackId != prevId) {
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
        val active = (item.id == activeTrackId)
        holder.bind(
            item,
            active,
            active && isActivePlaying,
            accentColor,
            onTrackClicked,
            onDownloadClicked,
            onDeleteClicked
        )
    }

    override fun getItemCount(): Int = items.size

    class TrackViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val root: View = itemView.findViewById(R.id.itemRoot)
        private val imgThumb: ImageView = itemView.findViewById(R.id.imgThumb)
        private val txtTitle: TextView = itemView.findViewById(R.id.txtItemTitle)
        private val txtSubtitle: TextView = itemView.findViewById(R.id.txtItemSubtitle)
        private val itemEqView: EqualizerBarsView = itemView.findViewById(R.id.itemEqView)
        private val txtDuration: TextView = itemView.findViewById(R.id.txtItemDuration)
        private val txtBadge: TextView = itemView.findViewById(R.id.txtItemBadge)
        private val btnDownload: ImageButton = itemView.findViewById(R.id.btnItemDownload)
        private val btnDelete: ImageButton = itemView.findViewById(R.id.btnItemDelete)

        fun bind(
            track: MediaTrack,
            isActive: Boolean,
            isAnimatingEq: Boolean,
            accentColor: Int,
            onClick: (MediaTrack) -> Unit,
            onDownload: (MediaTrack) -> Unit,
            onDelete: (MediaTrack) -> Unit
        ) {
            root.setBackgroundResource(
                if (isActive) R.drawable.bg_track_item_active else R.drawable.bg_track_item
            )
            txtTitle.text = track.title
            txtTitle.setTextColor(if (isActive) 0xFF1D4ED8.toInt() else 0xFF11182E.toInt())
            txtSubtitle.text = track.subtitle

            if (isActive) {
                txtDuration.visibility = View.GONE
                itemEqView.visibility = View.VISIBLE
                itemEqView.setBarColor(accentColor)
                itemEqView.setAnimating(isAnimatingEq)
            } else {
                itemEqView.setAnimating(false)
                itemEqView.visibility = View.GONE
                txtDuration.visibility = View.VISIBLE
                txtDuration.text = track.durationText
            }

            val isYtVideo = track.sourceType == SourceType.YOUTUBE_VIDEO
            val isBtPhone = track.sourceType == SourceType.BLUETOOTH_PHONE
            when {
                isYtVideo && !track.isLive -> {
                    txtBadge.visibility = View.GONE
                    btnDelete.visibility = View.GONE
                    btnDownload.visibility = View.VISIBLE
                    btnDownload.setOnClickListener { onDownload(track) }
                }
                isBtPhone -> {
                    txtBadge.visibility = View.GONE
                    btnDownload.visibility = View.GONE
                    btnDelete.visibility = View.VISIBLE
                    btnDelete.setOnClickListener { onDelete(track) }
                }
                else -> {
                    btnDownload.visibility = View.GONE
                    btnDelete.visibility = View.GONE
                    txtBadge.visibility = View.VISIBLE
                    txtBadge.text = track.badgeLabel
                }
            }

            ThumbnailLoader.loadInto(imgThumb, track)
            root.setOnClickListener { onClick(track) }
        }
    }
}
