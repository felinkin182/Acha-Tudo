package br.lipe.achatudo

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Caixinha na tela inicial: um toque abre a busca com o teclado pronto. */
class SearchWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(c.packageName, R.layout.widget)
        views.setOnClickPendingIntent(R.id.box, open(c))
        manager.updateAppWidget(ids, views)
    }

    companion object {
        fun open(c: Context): PendingIntent = PendingIntent.getActivity(
            c, 0, Intent(c, MainActivity::class.java).putExtra("focus", true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
