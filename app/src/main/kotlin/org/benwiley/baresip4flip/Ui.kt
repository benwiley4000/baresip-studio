package org.benwiley.baresip4flip

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

class Row(val title: String, val subtitle: String = "", val action: (() -> Unit)? = null)

/**
 * A list with its own highlight. The ListView never takes focus, so the activity
 * receives every key and there is no focus to lose.
 */
class RowList(private val context: Context) : BaseAdapter() {

    val view = ListView(context)
    private var rows: List<Row> = emptyList()

    var selected = 0
        private set

    init {
        view.adapter = this
        view.isFocusable = false
        view.itemsCanFocus = false
        view.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        view.setOnItemClickListener { _, _, position, _ ->
            select(position)
            activate()
        }
    }

    /** selection -1 means that no row is highlighted. */
    fun show(newRows: List<Row>, selection: Int = selected) {
        rows = newRows
        selected = selection.coerceIn(-1, rows.size - 1)
        notifyDataSetChanged()
        view.setSelection(maxOf(selected - 1, 0))
    }

    private fun select(position: Int) {
        selected = position
        notifyDataSetChanged()
    }

    fun move(step: Int, lowest: Int = 0) {
        if (rows.isEmpty()) return
        var next = selected + step
        if (next >= rows.size) next = lowest
        if (next < lowest) next = rows.size - 1
        select(next)
        // Keep one row of context above the highlight
        view.setSelection(maxOf(next - 1, 0))
    }

    fun activate(): Boolean {
        val action = rows.getOrNull(selected)?.action ?: return false
        action()
        return true
    }

    override fun getCount() = rows.size
    override fun getItem(position: Int) = rows[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val layout = convertView as? LinearLayout ?: LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(3), dp(6), dp(3))
            addView(text(context, 17f))
            addView(text(context, 13f))
        }
        val row = rows[position]
        val title = layout.getChildAt(0) as TextView
        val subtitle = layout.getChildAt(1) as TextView
        title.text = row.title
        subtitle.text = row.subtitle
        subtitle.visibility = if (row.subtitle.isEmpty()) View.GONE else View.VISIBLE
        subtitle.setTextColor(if (position == selected) Color.WHITE else Color.LTGRAY)
        layout.setBackgroundColor(if (position == selected) ACCENT else Color.TRANSPARENT)
        return layout
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    companion object {
        val ACCENT = Color.rgb(0x1f, 0x6f, 0xd0)

        fun text(context: Context, size: Float) = TextView(context).apply {
            textSize = size
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        fun header(context: Context, size: Float) = text(context, size).apply {
            gravity = Gravity.CENTER
            ellipsize = TextUtils.TruncateAt.START
        }
    }
}

/** The character a keypad key types, or null. */
fun keypadChar(keyCode: Int): Char? = when (keyCode) {
    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> '0' + (keyCode - KeyEvent.KEYCODE_0)
    in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ->
        '0' + (keyCode - KeyEvent.KEYCODE_NUMPAD_0)
    KeyEvent.KEYCODE_STAR -> '*'
    KeyEvent.KEYCODE_POUND -> '#'
    else -> null
}

fun isSelectKey(keyCode: Int) = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
        keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
