package io.github.realkhfan.onda.core

/** A Settings tool button: how many it has to do in its label, or greyed out with why there's nothing to do (backlog 17). */
data class ToolButton(val label: String, val enabled: Boolean, val why: String?) {
    companion object {
        /** [busy]: the label while it runs (or has something to undo), which keeps it open. */
        fun of(name: String, count: Int, nothing: String, busy: String? = null) = when {
            busy != null -> ToolButton(busy, true, null)
            count > 0 -> ToolButton("$name ($count)", true, null)
            else -> ToolButton(name, false, nothing)
        }
    }
}
