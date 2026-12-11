package com.studyfriend.app.data.bg

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.studyfriend.app.StudyApp

/** 接收前台通知栏「停止」按钮广播，安全取消对应后台长任务 */
class LongTaskActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_STOP_TASK) return
        val kindName = intent.getStringExtra(EXTRA_TASK_KIND)
        val kind = LongTaskKind.entries.firstOrNull { it.name == kindName }
        (context.applicationContext as? StudyApp)?.longTaskCoordinator?.cancel(kind)
    }

    companion object {
        const val ACTION_STOP_TASK = "com.studyfriend.app.action.STOP_LONG_TASK"
        const val EXTRA_TASK_KIND = "extra_task_kind"
    }
}
