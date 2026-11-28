/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.derpfest.customizations.preference

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.android.settings.R
import com.android.settingslib.widget.theme.R as SettingsThemeR
import org.derpfest.customizations.widget.DialogSurfaceBlur
import org.derpfest.support.preferences.SystemSettingsStore

/**
 * Opens a blurred grid of Quick Settings looks, the same kind of picker used for the status bar
 * clock chip. Tiles and sliders share the seven styles. The choice is applied as it is tapped and
 * restored if the dialog is cancelled.
 */
open class QsLookStylePreference(
    context: Context,
    attrs: AttributeSet?,
    private val kind: QsLookStylePreviewView.Kind,
) : Preference(context, attrs) {

    private var surfaceBlur: DialogSurfaceBlur? = null
    private var dialogConfirmed = false
    private var originalValue = DEFAULT_VALUE

    init {
        preferenceDataStore = SystemSettingsStore(context.contentResolver)
    }

    override fun onAttachedToHierarchy(preferenceManager: PreferenceManager) {
        super.onAttachedToHierarchy(preferenceManager)
        updateSummary()
    }

    override fun onClick() {
        val view = View.inflate(context, R.layout.dialog_qs_tile_icon_shape, null)
        val grid = view.findViewById<RecyclerView>(R.id.style_picker_grid)
        val labels = context.resources.getStringArray(R.array.qs_tile_style_entries)

        originalValue = currentValue()
        dialogConfirmed = false
        val selected = originalValue.toIntOrNull()
            ?.coerceIn(QsLookStylePreviewView.STOCK, QsLookStylePreviewView.SHAPES)
            ?: QsLookStylePreviewView.STOCK

        grid.layoutManager = GridLayoutManager(context, 2)
        grid.setHasFixedSize(true)
        val gap = context.resources.getDimensionPixelSize(
            SettingsThemeR.dimen.settingslib_expressive_space_extrasmall4,
        )
        grid.addItemDecoration(GridSpacingDecoration(gap))
        val adapter = StyleAdapter(context, labels, kind, selected)
        adapter.onStyleClick = { position ->
            adapter.selectedIndex = position
            applyStyle(position)
        }
        grid.adapter = adapter
        grid.scrollToPosition(selected)

        val builder = AlertDialog.Builder(context, R.style.QsTileIconShapeDialogTheme)
        builder.setTitle(title)
        builder.setView(view)
        builder.setNegativeButton(android.R.string.cancel, null)
        builder.setPositiveButton(android.R.string.ok) { _, _ ->
            dialogConfirmed = true
            updateSummary()
            callChangeListener(currentValue())
        }
        val created = builder.create()
        created.window?.let { window ->
            val density = context.resources.displayMetrics.density
            val maxWidth = (400 * density + 0.5f).toInt()
            val screenWidth = context.resources.displayMetrics.widthPixels
            val params = window.attributes
            params.width = minOf(maxWidth, (screenWidth * 0.92f).toInt())
            window.attributes = params
        }
        surfaceBlur = DialogSurfaceBlur(context)
        created.setOnShowListener { shown ->
            surfaceBlur?.attach(created)
            (shown as AlertDialog).window?.decorView?.let { clearDialogSolidBackgrounds(it) }
        }
        created.setOnDismissListener {
            if (!dialogConfirmed) {
                persistString(originalValue)
                callChangeListener(originalValue)
                updateSummary()
            }
            surfaceBlur?.detach()
            surfaceBlur = null
        }
        created.show()
    }

    private fun applyStyle(index: Int) {
        val value = index
            .coerceIn(QsLookStylePreviewView.STOCK, QsLookStylePreviewView.SHAPES)
            .toString()
        if (getPersistedString(DEFAULT_VALUE) == value) return
        persistString(value)
        callChangeListener(value)
    }

    private fun updateSummary() {
        val labels = context.resources.getStringArray(R.array.qs_tile_style_entries)
        val index = currentValue().toIntOrNull()
            ?.coerceIn(0, labels.lastIndex)
            ?: 0
        summary = labels[index]
    }

    private fun currentValue(): String = getPersistedString(DEFAULT_VALUE) ?: DEFAULT_VALUE

    private fun clearDialogSolidBackgrounds(root: View) {
        val grid = root.findViewById<View>(R.id.style_picker_grid)
        val content = grid?.parent as? View
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                clearOpaqueBackgrounds(root.getChildAt(i), content)
            }
        }
    }

    private fun clearOpaqueBackgrounds(view: View, exclude: View?) {
        if (view == exclude || view is Button) return
        view.setBackgroundResource(android.R.color.transparent)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                clearOpaqueBackgrounds(view.getChildAt(i), exclude)
            }
        }
    }

    private class GridSpacingDecoration(private val spacing: Int) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State,
        ) {
            outRect.set(spacing, spacing, spacing, spacing)
        }
    }

    private class StyleAdapter(
        context: Context,
        private val labels: Array<String>,
        private val kind: QsLookStylePreviewView.Kind,
        selected: Int,
    ) : RecyclerView.Adapter<StyleAdapter.Holder>() {

        private val inflater = LayoutInflater.from(context)
        var onStyleClick: ((Int) -> Unit)? = null
        var selectedIndex = selected
            set(value) {
                if (field == value) return
                val previous = field
                field = value
                if (previous >= 0) notifyItemChanged(previous)
                notifyItemChanged(value)
            }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            return Holder(inflater.inflate(R.layout.qs_look_style_list_item, parent, false))
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.itemView.isSelected = position == selectedIndex
            holder.itemView.contentDescription = labels[position]
            holder.label.text = labels[position]
            holder.preview.setKind(kind)
            holder.preview.setStyle(position, animate = false)
            holder.itemView.setOnClickListener {
                val index = holder.bindingAdapterPosition
                if (index != RecyclerView.NO_POSITION) onStyleClick?.invoke(index)
            }
        }

        override fun getItemCount(): Int = labels.size

        class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val label: TextView = itemView.findViewById(android.R.id.text1)
            val preview: QsLookStylePreviewView = itemView.findViewById(R.id.qs_look_style_item_preview)
        }
    }

    companion object {
        private const val DEFAULT_VALUE = "0"
    }
}

/** Card-tile look. Ignored while the panel style is classic circles. */
class QsTileStylePreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : QsLookStylePreference(context, attrs, QsLookStylePreviewView.Kind.TILES)

/** Brightness slider, Quick Settings volume slider, and volume-dialog tracks. */
class QsSliderStylePreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : QsLookStylePreference(context, attrs, QsLookStylePreviewView.Kind.SLIDER)
