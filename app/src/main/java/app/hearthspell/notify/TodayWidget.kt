package app.hearthspell.notify

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import app.hearthspell.MainActivity
import app.hearthspell.R
import app.hearthspell.container
import app.hearthspell.content.HelperKind
import app.hearthspell.ui.art.Art
import app.hearthspell.data.Spell
import app.hearthspell.data.cast
import app.hearthspell.domain.World
import app.hearthspell.ui.floorName
import app.hearthspell.ui.spellName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Today's chores on the home screen (#20): what is due today or late, must-dos first, with a box to tick each off
 * right there. A tick casts the spell, as in the tower; what's done today stays on the list, ticked.
 */
class TodayWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = later { update(context) }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_CAST) {
            val id = intent.getLongExtra(EXTRA_SPELL, -1)
            later {
                val c = context.container
                val w = Alarms.world(context)
                val s = w.spells.firstOrNull { it.id == id }
                if (s != null && !w.castToday(s.id)) {
                    c.dao.cast(s, w)
                    c.changed()
                }
            }
            return
        }
        super.onReceive(context, intent)
    }

    private fun later(block: suspend () -> Unit) {
        val pending = goAsync()
        scope.launch {
            try {
                block()
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private const val ACTION_CAST = "app.hearthspell.widget.CAST"
        private const val EXTRA_SPELL = "spell"

        suspend fun update(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, TodayWidget::class.java))
            if (ids.isEmpty()) return
            val onboarded = context.container.settings.now().onboarded
            val w = if (onboarded) Alarms.world(context) else null
            val list = w?.todayList.orEmpty()
            val done = list.count { w!!.castToday(it.id) }
            val imps = w?.let { ww -> ww.spells.count { ww.impOf(it) != null } } ?: 0
            for (id in ids) {
                val views = RemoteViews(context.packageName, R.layout.widget_today)
                views.setTextViewText(
                    R.id.today_sub,
                    if (list.isEmpty()) context.getString(R.string.widget_today_clear).takeIf { imps == 0 } ?: ""
                    else context.getString(R.string.widget_today_done, done, list.size),
                )
                views.setTextViewText(R.id.today_imp_count, imps.toString())
                views.setViewVisibility(R.id.today_imps, if (imps > 0) android.view.View.VISIBLE else android.view.View.GONE)
                views.setProgressBar(R.id.today_progress, 100, if (list.isEmpty()) 100 else done * 100 / list.size, false)
                val svc = Intent(context, TodayService::class.java)
                    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                svc.data = Uri.parse(svc.toUri(Intent.URI_INTENT_SCHEME))
                @Suppress("DEPRECATION")
                views.setRemoteAdapter(R.id.today_list, svc)
                views.setEmptyView(R.id.today_list, R.id.today_empty)
                val open = PendingIntent.getActivity(
                    context, 300,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra(Alarms.EXTRA_ROUTE, "tower"),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                views.setOnClickPendingIntent(R.id.today_head, open)
                views.setOnClickPendingIntent(R.id.today_empty, open)
                // Each row fills in its spell; the template must be mutable for that.
                val tick = PendingIntent.getBroadcast(
                    context, 301, Intent(context, TodayWidget::class.java).setAction(ACTION_CAST),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                views.setPendingIntentTemplate(R.id.today_list, tick)
                manager.updateAppWidget(id, views)
            }
            @Suppress("DEPRECATION")
            manager.notifyAppWidgetViewDataChanged(ids, R.id.today_list)
        }

        internal fun fillIn(spellId: Long): Intent = Intent().putExtra(EXTRA_SPELL, spellId)
    }
}

/** Feeds the widget's list. */
class TodayService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory = TodayFactory(applicationContext)
}

private class TodayFactory(private val context: Context) : RemoteViewsService.RemoteViewsFactory {
    private var world: World? = null
    private var items: List<Spell> = emptyList()

    override fun onCreate() {}

    override fun onDataSetChanged() {
        val w = runBlocking { if (context.container.settings.now().onboarded) Alarms.world(context) else null }
        world = w
        items = w?.todayList.orEmpty()
    }

    override fun onDestroy() {}

    override fun getCount() = items.size

    override fun getViewAt(position: Int): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_today_item)
        val s = items.getOrNull(position) ?: return v
        val w = world ?: return v
        val locale = context.resources.configuration.locales[0]
        val done = w.castToday(s.id)
        val must = s.must && !done
        v.setInt(R.id.item_root, "setBackgroundResource", when { done -> R.drawable.widget_row_done; must -> R.drawable.widget_row_must; else -> R.drawable.widget_row })
        v.setImageViewResource(R.id.item_helper, Art.helperRes(HelperKind.of(s.helper)))
        v.setInt(R.id.item_helper, "setImageAlpha", if (done) 110 else 255)
        v.setTextViewText(R.id.item_name, (if (must) "★ " else "") + spellName(s, locale))
        v.setTextColor(R.id.item_name, when { done -> 0xFF7D73A6.toInt(); must -> 0xFFFFD873.toInt(); else -> 0xFFFCEFD2.toInt() })
        val floor = w.floor(s.floorId)?.let { floorName(it, locale) }.orEmpty()
        v.setTextViewText(R.id.item_sub, if (must) context.getString(R.string.widget_today_must) + " · " + floor else floor)
        v.setTextColor(R.id.item_sub, if (must) 0xFFFFA36B.toInt() else if (done) 0xFF6A6290.toInt() else 0xFFA996E6.toInt())
        // The imp this chore let in sits on the right until it's done; then a green seal instead.
        val imp = if (done) null else w.impOf(s)
        if (imp != null) v.setImageViewResource(R.id.item_imp, Art.impRes(imp))
        v.setViewVisibility(R.id.item_imp, if (imp != null) View.VISIBLE else View.GONE)
        v.setViewVisibility(R.id.item_seal, if (done) View.VISIBLE else View.GONE)
        // Only an undone chore can be ticked; the whole row is the target, it's easier to hit.
        if (!done) v.setOnClickFillInIntent(R.id.item_root, TodayWidget.fillIn(s.id))
        return v
    }

    override fun getLoadingView(): RemoteViews? = null

    override fun getViewTypeCount() = 1

    override fun getItemId(position: Int) = items.getOrNull(position)?.id ?: position.toLong()

    override fun hasStableIds() = true
}
