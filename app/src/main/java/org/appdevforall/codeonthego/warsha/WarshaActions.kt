/*
 *  This file is part of Warsha, a modified version of Code on the Go (2026-12-27).
 *
 *  Warsha is free software: you can redistribute it and/or modify it under the terms of the GNU
 *  General Public License as published by the Free Software Foundation, either version 3 of the
 *  License, or (at your option) any later version. It comes WITHOUT ANY WARRANTY; see the GNU
 *  General Public License for more details: <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.warsha

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import dev.warsha.ui.HubActivity
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.markInvisible
import org.appdevforall.codeonthego.actions.requireContext
import org.appdevforall.codeonthego.actions.sidebar.AbstractSidebarAction
import kotlin.reflect.KClass

/** Opens the Warsha center from the home screen. */
class WarshaMainAction(
	context: Context,
) : ActionItem {
	override val id: String = "ide.main.warsha"
	override var label: String = context.getString(R.string.warsha_center)
	override var visible: Boolean = true
	override var enabled: Boolean = true
	override var icon: Drawable? = ContextCompat.getDrawable(context, R.drawable.warsha_ic_center)
	override var requiresUIThread: Boolean = true
	override var location: ActionItem.Location = ActionItem.Location.MAIN_SCREEN

	// Beside the terminal: the landscape layout puts everything after the third item in its own column.
	override val order: Int = 4

	override fun prepare(data: ActionData) {
		super.prepare(data)
		if (data.get(Context::class.java) == null) markInvisible()
	}

	override suspend fun execAction(data: ActionData): Any {
		val context = data.get(Context::class.java) ?: return false
		context.startActivity(Intent(context, HubActivity::class.java))
		return true
	}
}

/** Opens the Warsha center from the editor's sidebar. */
class WarshaSidebarAction(
	context: Context,
	override val order: Int,
) : AbstractSidebarAction() {
	override val id: String = "ide.editor.sidebar.warsha"
	override val fragmentClass: KClass<out Fragment>? = null

	init {
		label = context.getString(R.string.warsha_center)
		icon = ContextCompat.getDrawable(context, R.drawable.warsha_ic_center)
	}

	override suspend fun execAction(data: ActionData): Any {
		val context = data.requireContext()
		context.startActivity(Intent(context, HubActivity::class.java))
		return true
	}
}
