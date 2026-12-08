package com.suzu.test.ui.library

import android.graphics.Canvas
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.suzu.test.db.DatabaseProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LibraryDragHelper(
    private val scope: CoroutineScope,
    private val adapter: LibraryAdapter,
    private val isDragAllowed: () -> Boolean
) {

    private data class Move(val sourceId: Long, val anchorId: Long, val after: Boolean)
    private var pendingMove: Move? = null
    lateinit var itemTouchHelper: ItemTouchHelper
        private set

    fun attachToRecyclerView(recyclerView: RecyclerView) {
        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.START or ItemTouchHelper.END or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean {
                return false // 彻底禁用系统默认的 500ms 长按起拖，改用 1000ms 自定义触摸检测
            }

            override fun onMove(
                rv: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val fromPos = viewHolder.bindingAdapterPosition
                val toPos = target.bindingAdapterPosition
                val currentList = adapter.currentList
                if (fromPos < 0 || toPos < 0 || fromPos >= currentList.size || toPos >= currentList.size) {
                    return false
                }

                pendingMove = Move(currentList[fromPos].id, currentList[toPos].id, toPos > fromPos)
                val newList = currentList.toMutableList().apply {
                    add(toPos, removeAt(fromPos))
                }
                adapter.submitList(newList)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    pendingMove = null
                    viewHolder?.itemView?.apply {
                        elevation = 16f
                        scaleX = 1.05f
                        scaleY = 1.05f
                    }
                } else if (actionState == ItemTouchHelper.ACTION_STATE_IDLE) {
                    val move = pendingMove
                    pendingMove = null
                    if (move != null) {
                        val context = recyclerView.context

                        scope.launch {
                            withContext(Dispatchers.IO) {
                                val db = DatabaseProvider.getDatabase(context)
                                db.resourceDao().moveResourceAtAnchor(move.sourceId, move.anchorId, move.after)
                            }
                        }
                    }
                }
            }

            override fun clearView(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(rv, viewHolder)
                viewHolder.itemView.apply {
                    elevation = 0f
                    scaleX = 1.0f
                    scaleY = 1.0f
                }
            }

            override fun onChildDraw(
                c: Canvas,
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean
            ) {
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && isCurrentlyActive) {
                    viewHolder.itemView.elevation = 16f
                }
                super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
            }
        }

        itemTouchHelper = ItemTouchHelper(callback)
        itemTouchHelper.attachToRecyclerView(recyclerView)
    }

    fun startDrag(viewHolder: RecyclerView.ViewHolder) {
        if (isDragAllowed()) {
            itemTouchHelper.startDrag(viewHolder)
        }
    }

    fun detach() {
        if (::itemTouchHelper.isInitialized) {
            itemTouchHelper.attachToRecyclerView(null)
        }
    }
}
