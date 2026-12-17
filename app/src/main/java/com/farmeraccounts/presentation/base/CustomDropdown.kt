package com.farmeraccounts.presentation.base

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.ListPopupWindow
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.farmeraccounts.R
import com.google.android.material.card.MaterialCardView

/**
 * High-contrast, sunlight-readable dropdown selector (>=56dp touch height, >=18sp text)
 * with custom themed popup menu. Replaces standard Android [android.widget.Spinner]
 * and non-editable dropdowns in both XML layouts and programmatic Kotlin forms/dialogs.
 */
class CustomDropdown @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = com.google.android.material.R.attr.materialCardViewOutlinedStyle
) : MaterialCardView(context, attrs, defStyleAttr) {

    private val labelView: TextView
    private val arrowView: ImageView
    private var items: List<String> = emptyList()
    private var _selectedIndex: Int = -1
    private var hintText: CharSequence? = null
    private var onItemSelectedListener: ((index: Int, item: String) -> Unit)? = null
    private var activePopup: ListPopupWindow? = null

    /** Currently selected index, or -1 if no item is selected. */
    var selectedIndex: Int
        get() = _selectedIndex
        set(value) {
            setSelection(value, notify = false)
        }

    /** Convenience alias matching Spinner.selectedItemPosition. */
    val selectedItemPosition: Int
        get() = _selectedIndex

    /** Currently selected label, or null if nothing is selected. */
    val selectedItem: String?
        get() = items.getOrNull(_selectedIndex)

    init {
        val density = resources.displayMetrics.density
        val minTouchHeight = resources.getDimensionPixelSize(R.dimen.dropdown_min_height)
        val horizontalPadding = resources.getDimensionPixelSize(R.dimen.spacing_medium)
        val verticalPadding = (12 * density).toInt()

        minimumHeight = minTouchHeight
        radius = resources.getDimension(R.dimen.dropdown_corner_radius)
        cardElevation = 1f * density
        strokeWidth = resources.getDimensionPixelSize(R.dimen.card_stroke_width)
        strokeColor = ContextCompat.getColor(context, R.color.dropdown_border)
        setCardBackgroundColor(ContextCompat.getColor(context, R.color.surface))
        rippleColor = ContextCompat.getColorStateList(context, R.color.primary_container)
        isClickable = true
        isFocusable = true

        if (attrs != null) {
            val typedArray = context.obtainStyledAttributes(attrs, R.styleable.CustomDropdown)
            hintText = typedArray.getString(R.styleable.CustomDropdown_dropdownHint)
            typedArray.recycle()
        }

        val row = LinearLayout(context).apply {
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = minTouchHeight
            setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
        }

        labelView = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.text_size_body))
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        val iconSize = (24 * density).toInt()
        arrowView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                marginStart = (12 * density).toInt()
            }
            setImageResource(R.drawable.ic_dropdown_arrow)
            ImageViewCompat.setImageTintList(
                this,
                ContextCompat.getColorStateList(context, R.color.text_secondary)
            )
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        row.addView(labelView)
        row.addView(arrowView)
        addView(row)

        renderLabel()

        setOnClickListener {
            if (isEnabled && items.isNotEmpty()) {
                showDropdownPopup()
            }
        }
    }

    /**
     * Populates the dropdown options and selects [selectedIndex] (defaulting to 0 if non-empty)
     * without firing [onItemSelectedListener].
     */
    fun setItems(items: List<String>, selectedIndex: Int = if (items.isNotEmpty()) 0 else -1) {
        this.items = items
        _selectedIndex = if (selectedIndex in items.indices) selectedIndex else -1
        renderLabel()
    }

    /**
     * Updates the selected index. Pass [notify] = true to invoke [onItemSelectedListener].
     */
    fun setSelection(index: Int, notify: Boolean = false) {
        val clamped = if (index in items.indices) index else -1
        val changed = clamped != _selectedIndex
        _selectedIndex = clamped
        renderLabel()
        if (notify && clamped >= 0 && (changed || items.isNotEmpty())) {
            onItemSelectedListener?.invoke(clamped, items[clamped])
        }
    }

    /** Sets a placeholder shown when no option is selected. */
    fun setHint(hint: CharSequence?) {
        hintText = hint
        renderLabel()
    }

    /** Registers a callback invoked when the user chooses an option from the popup. */
    fun setOnItemSelectedListener(listener: ((index: Int, item: String) -> Unit)?) {
        onItemSelectedListener = listener
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        isClickable = enabled
        isFocusable = enabled
        alpha = if (enabled) 1f else 0.5f
        if (!enabled) {
            activePopup?.dismiss()
        }
    }

    override fun onDetachedFromWindow() {
        activePopup?.dismiss()
        activePopup = null
        super.onDetachedFromWindow()
    }

    private fun renderLabel() {
        val selected = selectedItem
        if (selected != null) {
            labelView.text = selected
            labelView.setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        } else {
            labelView.text = hintText ?: ""
            labelView.setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
        }
    }

    private fun showDropdownPopup() {
        activePopup?.dismiss()
        val popup = ListPopupWindow(context).apply {
            anchorView = this@CustomDropdown
            isModal = true
            width = this@CustomDropdown.width.takeIf { it > 0 } ?: ListPopupWindow.WRAP_CONTENT
            verticalOffset = (4 * resources.displayMetrics.density).toInt()
            setBackgroundDrawable(ContextCompat.getDrawable(context, R.drawable.bg_dropdown_popup))
            setAdapter(DropdownOptionAdapter(context, items, _selectedIndex))
            setOnItemClickListener { _, _, position, _ ->
                setSelection(position, notify = true)
                dismiss()
            }
            setOnDismissListener {
                arrowView.rotation = 0f
                if (activePopup === this) {
                    activePopup = null
                }
            }
        }
        activePopup = popup
        arrowView.rotation = 180f
        popup.show()
        popup.listView?.apply {
            divider = ContextCompat.getDrawable(context, R.color.divider)
            dividerHeight = resources.getDimensionPixelSize(R.dimen.divider_thickness)
        }
    }

    private class DropdownOptionAdapter(
        context: Context,
        private val options: List<String>,
        private val selectedIndex: Int
    ) : BaseAdapter() {

        private val inflater = LayoutInflater.from(context)
        private val selectedBgColor = ContextCompat.getColor(context, R.color.dropdown_selected_bg)
        private val selectedTextColor = ContextCompat.getColor(context, R.color.on_primary_container)
        private val defaultTextColor = ContextCompat.getColor(context, R.color.text_primary)

        override fun getCount(): Int = options.size

        override fun getItem(position: Int): String = options[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: inflater.inflate(R.layout.item_dropdown_option, parent, false)
            val label = view.findViewById<TextView>(R.id.tvOptionLabel)
            val isSelected = position == selectedIndex
            label.text = options[position]
            label.setTextColor(if (isSelected) selectedTextColor else defaultTextColor)
            label.setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
            view.setBackgroundColor(if (isSelected) selectedBgColor else Color.TRANSPARENT)
            return view
        }
    }
}
