package com.suzu.test.ime

import android.graphics.BitmapFactory
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.graphics.drawable.GradientDrawable
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.suzu.test.databinding.ItemImageGridBinding
import com.suzu.test.ime.theme.KeyboardTheme

class ImageAdapter(
    private val onItemClick: (ImageItem) -> Unit,
    private val onItemLongClick: (ImageItem, View) -> Unit
) : RecyclerView.Adapter<ImageAdapter.ImageViewHolder>() {

    private val items = mutableListOf<ImageItem>()
    private var wallpaperVisible = false

    fun setWallpaperVisible(visible: Boolean) {
        if (wallpaperVisible == visible) return
        wallpaperVisible = visible
        notifyDataSetChanged()
    }

    fun submitList(newItems: List<ImageItem>, onSubmitted: (() -> Unit)? = null) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
        onSubmitted?.invoke()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ImageViewHolder {
        val binding = ItemImageGridBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ImageViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ImageViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun onViewRecycled(holder: ImageViewHolder) {
        super.onViewRecycled(holder)
        Glide.with(holder.itemView.context).clear(holder.binding.ivThumbnail)
    }

    override fun getItemCount(): Int = items.size

    inner class ImageViewHolder(
        val binding: ItemImageGridBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private val background = GradientDrawable().apply {
            cornerRadius = 4 * itemView.resources.displayMetrics.density
        }
        private val placeholderDrawable = ColorDrawable()
        private var appliedTheme: KeyboardTheme? = null

        init {
            binding.flItemRoot.background = background
            itemView.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) onItemClick(items[position])
            }
            itemView.setOnLongClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) onItemLongClick(items[position], itemView)
                true
            }
        }

        fun bind(item: ImageItem) {
            val theme = KeyboardTheme.current(itemView.context)
            val itemColor = if (wallpaperVisible) ColorUtils.setAlphaComponent(theme.itemBgColor, 80) else theme.itemBgColor
            if (appliedTheme !== theme || placeholderDrawable.color != itemColor) {
                appliedTheme = theme
                placeholderDrawable.color = itemColor
                background.setColor(itemColor)
                background.setStroke(itemView.resources.displayMetrics.density.toInt().coerceAtLeast(1), theme.itemBorderColor)
            }
            binding.flItemRoot.isSelected = false

            when (item) {
                is ImageItem.AssetSample -> {
                    binding.tvFormatBadge.visibility = View.VISIBLE
                    binding.tvFormatBadge.text = item.badgeText
                    try {
                        val inputStream = itemView.context.assets.open(item.assetFileName)
                        val bitmap = BitmapFactory.decodeStream(inputStream)
                        inputStream.close()
                        binding.ivThumbnail.setImageBitmap(bitmap)
                    } catch (e: Exception) {
                        Glide.with(itemView.context)
                            .load("file:///android_asset/${item.assetFileName}")
                            .override(250, 250)
                            .placeholder(placeholderDrawable)
                            .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                            .into(binding.ivThumbnail)
                    }
                }
                is ImageItem.MediaStoreImage -> {
                    binding.tvFormatBadge.visibility = View.GONE
                    Glide.with(itemView.context)
                        .asBitmap()
                        .load(item.uri)
                        .override(250, 250)
                        .centerCrop()
                        .placeholder(placeholderDrawable)
                        .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                        .into(binding.ivThumbnail)
                }
                is ImageItem.SuzuResource -> {
                    val isGif = item.format.equals("gif", ignoreCase = true)
                    binding.tvFormatBadge.visibility = if (isGif) View.VISIBLE else View.GONE
                    Glide.with(itemView.context)
                        .asBitmap()
                        .load(item.file)
                        .override(250, 250)
                        .centerCrop()
                        .placeholder(placeholderDrawable)
                        .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                        .into(binding.ivThumbnail)
                }
            }
        }
    }
}
